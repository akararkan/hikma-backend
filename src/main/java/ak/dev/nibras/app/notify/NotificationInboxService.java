package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.post.cassandra.entity.NotificationEntity;
import ak.dev.nibras.app.post.cassandra.entity.NotificationLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.NotificationLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.user.dto.response.NotificationResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.NotificationCategory;
import ak.dev.nibras.app.user.enums.NotificationType;
import ak.dev.nibras.app.user.realtime.NotificationRedisPublisher;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Inbox v2 on top of the existing Cassandra inbox: cursor pages with filters, "seen" vs "read", the two badge counts and
 * the new SSE events. Nothing here changes how rows are written; it only reads them and adds side state.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationInboxService {

    static final int SCAN_LIMIT = 100;      // unseen is counted over the newest rows only ("99+" territory)
    static final int MAX_ROUNDS = 5;

    private final CassandraNotificationService cassandra;
    private final NotificationLookupRepository lookups;
    private final NotificationSeenStore seenStore;
    private final NotificationActorTrail trail;
    private final NotificationService legacy;
    private final UserRepository users;
    private final NotificationRedisPublisher publisher;
    /** Edit / delete own posts: resolves at read time whether the post a row points at is still there (optional so older wiring still builds). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository postRows;

    static final String UNAVAILABLE_TEXT = "This post is no longer available.";

    // ── DTOs ────────────────────────────────────────────────────────────────

    public record ActorView(UUID id, String username, String fullName, String profileImage) {}
    public record Actionable(String kind, UUID targetUserId) {}

    /** Every legacy {@link NotificationResponse} field plus the v2 additions (contract §2.1). */
    public record Item(
            UUID id, NotificationType type, NotificationCategory category, String title, String body,
            UUID actorId, String actorUsername, String actorFullName, String actorProfileImage,
            long aggregateCount, UUID lastActorId, String lastActorUsername,
            UUID resourceId, String resourceType, String deepLink,
            boolean isRead, LocalDateTime readAt, LocalDateTime createdAt,
            // ── v2 ──
            String typeKey, String priority, String text, List<ActorView> actors, long actorCount,
            boolean seen, LocalDateTime seenAt, String route, String targetType, UUID targetId,
            String thumbnailUrl, Actionable actionable,
            // additive: true when the post this row points at was deleted or removed (the text snippet is then never sent)
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean unavailable) {
        public Item(UUID id, NotificationType type, NotificationCategory category, String title, String body,
                    UUID actorId, String actorUsername, String actorFullName, String actorProfileImage,
                    long aggregateCount, UUID lastActorId, String lastActorUsername,
                    UUID resourceId, String resourceType, String deepLink,
                    boolean isRead, LocalDateTime readAt, LocalDateTime createdAt,
                    String typeKey, String priority, String text, List<ActorView> actors, long actorCount,
                    boolean seen, LocalDateTime seenAt, String route, String targetType, UUID targetId,
                    String thumbnailUrl, Actionable actionable) {
            this(id, type, category, title, body, actorId, actorUsername, actorFullName, actorProfileImage, aggregateCount, lastActorId,
                    lastActorUsername, resourceId, resourceType, deepLink, isRead, readAt, createdAt, typeKey, priority, text, actors,
                    actorCount, seen, seenAt, route, targetType, targetId, thumbnailUrl, actionable, null);
        }
    }

    public record Page(List<Item> items, String nextCursor, long unseen, long unread) {}
    public record Counts(long unseen, long unread) {}

    // ── list ────────────────────────────────────────────────────────────────

    public Page list(UUID me, String cursor, int limit, String filterRaw, String lang) {
        NotificationCatalogue.Filter filter = parseFilter(filterRaw);
        int n = Math.max(1, Math.min(limit, 50));
        Instant before = decodeCursor(cursor);

        List<NotificationEntity> picked = new ArrayList<>();
        Instant lastConsumed = null;
        boolean exhausted = false;
        for (int round = 0; round < MAX_ROUNDS && picked.size() < n && !exhausted; round++) {
            int fetch = Math.min(200, Math.max(n, 20) * (filter == NotificationCatalogue.Filter.ALL ? 1 : 3));
            List<NotificationEntity> rows = before == null ? cassandra.inbox(me, fetch) : cassandra.inboxAfter(me, before, fetch);
            if (rows.isEmpty()) { exhausted = true; break; }
            for (NotificationEntity row : rows) {
                lastConsumed = row.getCreatedAt();
                if (matches(row, filter)) { picked.add(row); if (picked.size() == n) break; }
            }
            before = lastConsumed;
            if (rows.size() < fetch) exhausted = true;
        }
        String next = null;
        if (picked.size() == n && lastConsumed != null) next = encodeCursor(lastConsumed, picked.get(picked.size() - 1).getNotificationId());
        else if (!exhausted && lastConsumed != null) next = encodeCursor(lastConsumed, null);   // scan limit hit: keep going from here

        Counts c = counts(me);
        return new Page(toItems(me, picked, lang), next, c.unseen(), c.unread());
    }

    private static boolean matches(NotificationEntity row, NotificationCatalogue.Filter f) {
        return NotificationCatalogue.forKind(row.getType()).matches(f);
    }

    private List<Item> toItems(UUID me, List<NotificationEntity> rows, String lang) {
        if (rows.isEmpty()) return List.of();
        Set<UUID> userIds = new HashSet<>();
        Map<UUID, List<UUID>> trails = new HashMap<>();
        for (NotificationEntity r : rows) {
            if (r.getActorId() != null) userIds.add(r.getActorId());
            if (r.getLastActorId() != null) userIds.add(r.getLastActorId());
            List<UUID> t = trail.latest(r.getNotificationId());
            trails.put(r.getNotificationId(), t);
            userIds.addAll(t);
        }
        Map<UUID, User> byId = users.findActiveByIdIn(userIds).stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        Set<UUID> seenIds = seenStore.seenAmong(me, rows.stream().map(NotificationEntity::getNotificationId).toList());

        Set<UUID> gone = unavailablePosts(rows);
        List<Item> out = new ArrayList<>(rows.size());
        for (NotificationEntity r : rows) {
            Item it = toItem(r, byId, trails.getOrDefault(r.getNotificationId(), List.of()), seenIds, lang);
            out.add(r.getResourceId() != null && gone.contains(r.getResourceId()) ? unavailable(it) : it);
        }
        return out;
    }

    /**
     * Which of the posts / reels these rows point at are deleted, removed or gone, looked up now (one read per post of the page) so a
     * deletion shows at once without rewriting any row. A lookup that fails marks nothing (the row is shown as before).
     */
    private Set<UUID> unavailablePosts(List<NotificationEntity> rows) {
        if (postRows == null) return Set.of();
        Set<UUID> ids = new LinkedHashSet<>();
        for (NotificationEntity r : rows) {
            if (r.getResourceId() != null && ("Post".equals(r.getResourceType()) || "Reel".equals(r.getResourceType()))) ids.add(r.getResourceId());
        }
        if (ids.isEmpty()) return Set.of();
        Set<UUID> gone = new HashSet<>();
        try {
            Map<UUID, ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity> found = new HashMap<>();
            for (var p : postRows.findAllById(ids)) found.put(p.getId(), p);
            for (UUID id : ids) {
                var p = found.get(id);
                if (p == null || "DELETED".equalsIgnoreCase(p.getStatus()) || "REMOVED".equalsIgnoreCase(p.getStatus())) gone.add(id);
            }
        } catch (Exception e) {
            log.debug("[NOTIF] post availability lookup skipped: {}", e.getClass().getSimpleName());
            return Set.of();
        }
        return gone;
    }

    /** The row of a post that is gone: same actors and time, but no snippet, no thumbnail and a generic line. */
    static Item unavailable(Item i) {
        return new Item(i.id(), i.type(), i.category(), i.title(), UNAVAILABLE_TEXT, i.actorId(), i.actorUsername(), i.actorFullName(),
                i.actorProfileImage(), i.aggregateCount(), i.lastActorId(), i.lastActorUsername(), i.resourceId(), i.resourceType(),
                i.deepLink(), i.isRead(), i.readAt(), i.createdAt(), i.typeKey(), i.priority(), UNAVAILABLE_TEXT, i.actors(), i.actorCount(),
                i.seen(), i.seenAt(), i.route(), i.targetType(), i.targetId(), null, null, Boolean.TRUE);
    }

    private Item toItem(NotificationEntity r, Map<UUID, User> byId, List<UUID> trailIds, Set<UUID> seenIds, String lang) {
        NotificationType type = parseType(r.getType());
        NotificationCatalogue cat = NotificationCatalogue.forKind(r.getType());
        long count = r.getAggregateCount() == null ? 1 : Math.max(1, r.getAggregateCount());

        // newest first: the trail, then whoever the row itself records
        LinkedHashSet<UUID> order = new LinkedHashSet<>(trailIds);
        if (r.getLastActorId() != null) order.add(r.getLastActorId());
        if (r.getActorId() != null) order.add(r.getActorId());
        List<ActorView> actors = order.stream().map(byId::get).filter(Objects::nonNull).limit(NotificationActorTrail.MAX)
                .map(u -> new ActorView(u.getId(), u.getUsername(), u.getFullName(), u.getProfileImage())).toList();

        User primary = byId.get(r.getLastActorId() != null ? r.getLastActorId() : r.getActorId());
        User last = byId.get(r.getLastActorId());
        String text = NotificationTextRenderer.render(cat, actors.stream().map(a -> a.fullName() == null || a.fullName().isBlank() ? "@" + a.username() : a.fullName()).toList(),
                count, NotificationRoutes.nounOf(r.getResourceType()), lang);
        boolean read = Boolean.TRUE.equals(r.getRead());
        boolean seen = read || seenIds.contains(r.getNotificationId());
        String deepLink = ak.dev.nibras.app.common.notification.NotificationDeepLinks.deepLinkOf(r.getResourceType(), r.getResourceId());

        Actionable action = null;
        if ("NEW_FOLLOWER".equals(r.getType())) action = new Actionable("FOLLOW_BACK", r.getActorId());
        else if ("FOLLOW_REQUEST".equals(r.getType()) || "CONNECTION_REQUEST".equals(r.getType())) action = new Actionable("ACCEPT_DECLINE", r.getActorId());

        return new Item(r.getNotificationId(), type, NotificationCategory.of(type), r.getTitle(), r.getBody(),
                primary == null ? r.getActorId() : primary.getId(), primary == null ? null : primary.getUsername(),
                primary == null ? null : primary.getFullName(), primary == null ? null : primary.getProfileImage(),
                count, r.getLastActorId(), last == null ? null : last.getUsername(),
                r.getResourceId(), r.getResourceType(), deepLink,
                read, null, LocalDateTime.ofInstant(r.getCreatedAt(), ZoneOffset.UTC),
                cat.key(), cat.priority().name(), text, actors, count, seen, null,
                NotificationRoutes.of(r.getType(), r.getResourceType(), r.getResourceId()),
                NotificationRoutes.targetTypeOf(r.getResourceType()), r.getResourceId(), null, action);
    }

    // ── counts ──────────────────────────────────────────────────────────────

    /** unread = the server's counter; unseen = unread rows among the newest {@value #SCAN_LIMIT} that were never shown. */
    public Counts counts(UUID me) {
        long unread = Optional.ofNullable(cassandra.unreadCountFor(me)).orElse(0L);
        List<NotificationEntity> rows = cassandra.inbox(me, SCAN_LIMIT);
        List<UUID> unreadIds = rows.stream().filter(r -> !Boolean.TRUE.equals(r.getRead())).map(NotificationEntity::getNotificationId).toList();
        Set<UUID> seen = seenStore.seenAmong(me, unreadIds);
        long unseen = unreadIds.stream().filter(id -> !seen.contains(id)).count();
        return new Counts(Math.min(unseen, unread == 0 ? unseen : Math.max(unread, unseen)), Math.max(unread, 0));
    }

    // ── state changes ───────────────────────────────────────────────────────

    public Map<String, Object> markSeen(UUID me, Collection<UUID> ids) {
        List<UUID> owned = owned(me, ids);
        int updated = seenStore.markSeen(me, owned);
        Counts c = counts(me);
        if (!owned.isEmpty()) publish(me, "seen", Map.of("ids", owned));
        publishCounts(me, c);
        return Map.of("updated", updated, "unseen", c.unseen(), "unread", c.unread());
    }

    public Map<String, Object> markRead(UUID me, Collection<UUID> ids) {
        List<UUID> owned = owned(me, ids);
        int updated = owned.isEmpty() ? 0 : legacy.markManyRead(owned);
        seenStore.markSeen(me, owned);
        Counts c = counts(me);
        publishCounts(me, c);
        return Map.of("updated", updated, "unseen", c.unseen(), "unread", c.unread());
    }

    public Map<String, Object> readAll(UUID me) {
        List<UUID> ids = cassandra.inbox(me, 200).stream().map(NotificationEntity::getNotificationId).toList();
        legacy.markAllRead();
        seenStore.markSeen(me, ids);
        Counts c = counts(me);
        publishCounts(me, c);
        return Map.of("updated", ids.size(), "unseen", 0L, "unread", c.unread());
    }

    /** The user opened it (tap on a push or on the inbox row): read + seen, and tell the other devices to dismiss it. */
    public void opened(UUID me, UUID id, String source) {
        List<UUID> owned = owned(me, List.of(id));
        if (owned.isEmpty()) return;
        legacy.markOneRead(id);
        seenStore.markSeen(me, owned);
        publish(me, "dismiss", Map.of("ids", owned, "reason", "READ_ELSEWHERE"));
        publishCounts(me, counts(me));
        log.debug("[NOTIF] opened {} via {}", id, source);
    }

    private List<UUID> owned(UUID me, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        List<UUID> unique = ids.stream().filter(Objects::nonNull).distinct().limit(200).toList();
        List<UUID> out = new ArrayList<>();
        for (NotificationLookupEntity l : lookups.findAllById(unique)) if (me.equals(l.getUserId())) out.add(l.getNotificationId());
        return out;
    }

    private void publishCounts(UUID me, Counts c) {
        publish(me, "unread-count", Map.of("count", c.unread(), "unseen", c.unseen(), "unread", c.unread()));
    }

    private void publish(UUID me, String event, Object payload) {
        try {
            publisher.publish(me, eventName(event), payload);
        } catch (Exception e) { log.debug("[NOTIF] sse publish skipped: {}", e.getMessage()); }
    }

    private static NotificationRedisPublisher.SseEventName eventName(String wire) {
        return switch (wire) {
            case "seen" -> NotificationRedisPublisher.SseEventName.SEEN;
            case "dismiss" -> NotificationRedisPublisher.SseEventName.DISMISS;
            default -> NotificationRedisPublisher.SseEventName.UNREAD_COUNT;
        };
    }

    // ── cursor / parsing ────────────────────────────────────────────────────

    static String encodeCursor(Instant at, UUID id) {
        String raw = at.toEpochMilli() + ":" + (id == null ? "" : id);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Instant decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            return Instant.ofEpochMilli(Long.parseLong(raw.split(":", 2)[0]));
        } catch (Exception e) {
            throw NscErrors.badRequest(NscErrors.NOTIFICATION_BAD_CURSOR, NscErrors.NOTIFICATION_BAD_CURSOR_MSG);
        }
    }

    static NotificationCatalogue.Filter parseFilter(String raw) {
        if (raw == null || raw.isBlank()) return NotificationCatalogue.Filter.ALL;
        try {
            NotificationCatalogue.Filter f = NotificationCatalogue.Filter.valueOf(raw.trim().toUpperCase());
            if (f == NotificationCatalogue.Filter.NONE) throw new IllegalArgumentException();
            return f;
        } catch (IllegalArgumentException e) {
            throw NscErrors.badRequest(NscErrors.NOTIFICATION_BAD_FILTER, NscErrors.NOTIFICATION_BAD_FILTER_MSG);
        }
    }

    private static NotificationType parseType(String name) {
        try { return NotificationType.valueOf(name); } catch (Exception e) { return NotificationType.SYSTEM_MESSAGE; }
    }
}

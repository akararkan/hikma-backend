package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.request.ShareRefDto;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.permission.ChatPermissionEngine;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.notify.NscErrors;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

/**
 * Options · suggestions · send · link · resolve · events (brief §10–13; contract §5). Every recipient is re-checked
 * (blocked, may-message, can-see), the content is re-checked, the send is idempotent per (sender, key), and the public
 * share count only counts in-app sends (de-duplicated inside a short window).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareService {

    private final ShareableContentService content;
    private final ShareLinkService links;
    private final ShareProperties props;
    private final ConversationService conversations;
    private final MessageService messages;
    private final ChatPermissionEngine permissions;
    private final UserBlockRepository blocks;
    private final NamedParameterJdbcTemplate jdbc;
    private final RateLimiter rateLimiter;
    private final CassandraShareService postShares;
    private final CassandraNotificationService notifications;
    private final ObjectMapper json;

    // ── DTOs ────────────────────────────────────────────────────────────────

    public record OptionsResponse(boolean shareable, String unavailableReason, ShareMatrix.Actions allowed,
                                  Map<String, String> reasons, int maxRecipients) {}

    public record Person(UUID id, String username, String fullName, String profileImage, String kind, boolean canReceive) {}
    public record GroupRow(UUID conversationId, String title, String avatarKey, int memberCount, String kind) {}
    public record Suggestions(List<Person> people, List<GroupRow> groups) {}

    public record Recipient(String type, UUID id) {}
    public record SendRequest(String contentType, String contentId, List<Recipient> recipients, String message, String idempotencyKey) {}
    public record RecipientResult(String type, UUID id, String status, UUID conversationId, Long messageId) {}
    public record SendResponse(UUID shareId, boolean replayed, int sent, int total, List<RecipientResult> results) {}

    public record LinkResponse(String token, String url, boolean created) {}

    public record ResolveSummary(String authorUsername, String authorFullName, String caption, String thumbnailUrl, Double aspectRatio) {}
    public record ResolveResponse(boolean available, String contentType, String contentId, String appRoute, String webUrl, ResolveSummary summary) {}

    // ── options ─────────────────────────────────────────────────────────────

    public OptionsResponse options(UUID viewer, ShareContentType type, String id) {
        ShareableContent c = content.resolve(type, id, viewer);
        ShareMatrix.Options o = optionsFor(c, props.isQrEnabled());
        String why = !c.found() ? "NOT_FOUND" : (o.unavailable() == null && c.available() ? null
                : (o.unavailable() != null ? o.unavailable().name() : ShareCardService.reason(c)));
        boolean shareable = c.found() && c.available() && o.shareable();
        return new OptionsResponse(shareable, shareable ? null : (why == null ? "NOT_VISIBLE" : why),
                shareable ? o.allowed() : ShareMatrix.Actions.NONE, shareable ? o.reasons() : Map.of(), props.getMaxRecipients());
    }

    /** The matrix applied to a resolved item (pure; shared with the chat-card validator). */
    static ShareMatrix.Options optionsFor(ShareableContent c, boolean qrEnabled) {
        if (!c.found()) return new ShareMatrix.Options(false, ShareMatrix.Unavailable.NOT_FOUND, ShareMatrix.Actions.NONE, Map.of());
        if (c.unavailable() != null && c.unavailable() != ShareMatrix.Unavailable.NOT_APPROVED)
            return new ShareMatrix.Options(false, c.unavailable(), ShareMatrix.Actions.NONE, Map.of());
        return ShareMatrix.options(new ShareMatrix.Input(c.type(), c.visibility(), c.viewerIsOwner(), c.approved(),
                c.sharingAllowed(), c.storyReshareAllowed(), qrEnabled));
    }

    // ── suggestions ─────────────────────────────────────────────────────────

    public Suggestions suggestions(UUID viewer, ShareContentType type, String id, String q, int limit) {
        int n = Math.max(1, Math.min(limit, 50));
        ShareableContent c = content.resolve(type, id, viewer);
        List<Person> people = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        String query = q == null ? "" : q.trim();

        if (query.isEmpty()) {
            jdbc.query("""
                    SELECT other.user_id AS uid, max(c.last_message_at) AS lm
                    FROM conversation_members me
                    JOIN conversations c ON c.id = me.conversation_id AND c.type = 'DIRECT' AND c.deleted_at IS NULL
                    JOIN conversation_members other ON other.conversation_id = me.conversation_id AND other.user_id <> me.user_id
                    WHERE me.user_id = :me AND me.status = 'ACTIVE' AND other.status = 'ACTIVE'
                    GROUP BY other.user_id ORDER BY lm DESC NULLS LAST LIMIT :n
                    """, new MapSqlParameterSource("me", viewer).addValue("n", n * 2),
                    rs -> { UUID uid = rs.getObject("uid", UUID.class); if (seen.add(uid)) addPerson(people, uid, "RECENT", c, viewer); });
        } else {
            String like = "%" + query.replace("%", "").replace("_", "") + "%";
            jdbc.query("""
                    SELECT u.id AS uid FROM users u
                    WHERE u.deleted_at IS NULL AND u.id <> :me
                      AND (u.username ILIKE :q OR u.fname ILIKE :q OR u.lname ILIKE :q OR (u.fname || ' ' || u.lname) ILIKE :q)
                    ORDER BY u.username LIMIT :n
                    """, new MapSqlParameterSource("me", viewer).addValue("q", like).addValue("n", n * 2),
                    rs -> { UUID uid = rs.getObject("uid", UUID.class); if (seen.add(uid)) addPerson(people, uid, "SEARCH", c, viewer); });
        }
        List<Person> allowed = people.stream().filter(p -> p != null).limit(n).toList();

        List<GroupRow> groups = new ArrayList<>();
        jdbc.query("""
                SELECT c.id, c.title, c.avatar_key, c.member_count FROM conversation_members me
                JOIN conversations c ON c.id = me.conversation_id AND c.type = 'GROUP' AND c.deleted_at IS NULL
                WHERE me.user_id = :me AND me.status = 'ACTIVE'
                  AND (:q = '' OR c.title ILIKE :like)
                ORDER BY c.last_message_at DESC NULLS LAST LIMIT 8
                """, new MapSqlParameterSource("me", viewer).addValue("q", query).addValue("like", "%" + query + "%"),
                rs -> { groups.add(new GroupRow(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("avatar_key"),
                        rs.getInt("member_count"), "RECENT")); });
        return new Suggestions(allowed, groups);
    }

    private void addPerson(List<Person> out, UUID uid, String kind, ShareableContent c, UUID viewer) {
        try {
            if (blocks.isBlockedBetween(viewer, uid)) return;                      // blocked people are never offered
            if (c.found() && c.type() != ShareContentType.TAG && !content.recipientCanSee(c, uid)) return;   // cannot open the item
            SendDecision d = permissions.authorizeDirectSend(viewer, uid);
            if (d == SendDecision.DENY) return;
            var r = content.resolve(ShareContentType.PROFILE, uid, viewer);
            if (!r.found()) return;
            out.add(new Person(uid, r.authorUsername(), r.authorFullName(), r.authorAvatar(), kind, true));
        } catch (Exception e) {
            log.debug("[SHARE] suggestion skipped {}: {}", uid, e.getMessage());
        }
    }

    // ── send ────────────────────────────────────────────────────────────────

    public SendResponse send(UUID sender, SendRequest req) {
        if (req == null || req.idempotencyKey() == null || req.idempotencyKey().isBlank() || req.idempotencyKey().length() > 64)
            throw NscErrors.badRequest(NscErrors.SHARE_IDEMPOTENCY_KEY_REQUIRED, NscErrors.SHARE_IDEMPOTENCY_KEY_REQUIRED_MSG);
        List<Recipient> recipients = dedupe(req.recipients());
        if (recipients.isEmpty()) throw NscErrors.badRequest(NscErrors.SHARE_NO_RECIPIENTS, NscErrors.SHARE_NO_RECIPIENTS_MSG);
        if (recipients.size() > props.getMaxRecipients())
            throw NscErrors.badRequest(NscErrors.SHARE_TOO_MANY_RECIPIENTS, NscErrors.SHARE_TOO_MANY_RECIPIENTS_MSG.formatted(props.getMaxRecipients()));
        ShareContentType type = ShareContentType.parse(req.contentType())
                .orElseThrow(() -> NscErrors.badRequest(NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG));

        // Replay: the same (sender, key) returns the stored result and sends nothing twice.
        Optional<SendResponse> replay = storedResult(sender, req.idempotencyKey());
        if (replay.isPresent()) return replay.get();

        try {
            rateLimiter.check("share", sender, props.getRatePerMinute(), Duration.ofMinutes(1));
        } catch (RateLimitExceededException e) {
            throw NscErrors.of(HttpStatus.TOO_MANY_REQUESTS, NscErrors.SHARE_RATE_LIMITED, NscErrors.SHARE_RATE_LIMITED_MSG);
        }

        ShareableContent c = content.resolve(type, req.contentId(), sender);
        if (!c.found()) throw NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND_MSG);
        ShareMatrix.Options o = optionsFor(c, false);
        if (!c.available() || !o.shareable() || !o.allowed().sendInApp())
            throw NscErrors.of(HttpStatus.FORBIDDEN, NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG);

        UUID shareId = UUID.randomUUID();
        UUID contentKey = c.id() != null ? c.id() : UUID.nameUUIDFromBytes(("tag:" + c.tag()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try {
            jdbc.update("INSERT INTO shares (id, sender_id, content_type, content_id, channel, recipients_count, idempotency_key) VALUES (:id,:s,:t,:c,'CHAT',0,:k)",
                    new MapSqlParameterSource("id", shareId).addValue("s", sender).addValue("t", type.name()).addValue("c", contentKey).addValue("k", req.idempotencyKey()));
        } catch (DuplicateKeyException raced) {
            return storedResult(sender, req.idempotencyKey()).orElse(new SendResponse(null, true, 0, recipients.size(), List.of()));
        }

        List<RecipientResult> results = new ArrayList<>();
        int sent = 0, i = 0;
        for (Recipient r : recipients) {
            RecipientResult rr = sendOne(sender, shareId, i++, r, c, type, contentKey, req.message());
            results.add(rr);
            if (rr.status().equals("SENT") || rr.status().equals("REQUEST")) sent++;
        }
        SendResponse out = new SendResponse(shareId, false, sent, recipients.size(), results);
        jdbc.update("UPDATE shares SET recipients_count = :n, result_json = :j WHERE id = :id",
                new MapSqlParameterSource("n", sent).addValue("j", write(out)).addValue("id", shareId));
        return out;
    }

    private RecipientResult sendOne(UUID sender, UUID shareId, int index, Recipient r, ShareableContent c,
                                    ShareContentType type, UUID contentKey, String message) {
        String rtype = r.type() == null ? "" : r.type().toUpperCase();
        try {
            UUID conversationId;
            boolean request = false;
            if (rtype.equals("USER")) {
                if (r.id().equals(sender)) return new RecipientResult("USER", r.id(), "NOT_ALLOWED", null, null);
                if (blocks.isBlockedBetween(sender, r.id())) return new RecipientResult("USER", r.id(), "BLOCKED", null, null);
                if (!content.recipientCanSee(c, r.id())) return new RecipientResult("USER", r.id(), "CANNOT_VIEW", null, null);
                SendDecision d = permissions.authorizeDirectSend(sender, r.id());
                if (d == SendDecision.DENY) return new RecipientResult("USER", r.id(), "NOT_ALLOWED", null, null);
                request = d == SendDecision.ROUTE_TO_REQUEST;
                conversationId = conversations.createDirect(sender, r.id()).id();
            } else if (rtype.equals("GROUP")) {
                conversationId = r.id();            // membership + group send policy are enforced by MessageService.send
            } else {
                return new RecipientResult(rtype, r.id(), "NOT_ALLOWED", null, null);
            }

            SendMessageRequest m = new SendMessageRequest();
            m.setClientNonce(("share-" + shareId + "-" + index));
            if (type == ShareContentType.TAG) {
                m.setType(MessageType.TEXT);
                m.setBody(((message == null || message.isBlank()) ? "" : message.strip() + "\n") + links.tagUrl(c.tag()));
            } else {
                m.setType(MessageType.SHARE);
                m.setBody(message == null || message.isBlank() ? null : message.strip());
                ShareRefDto ref = new ShareRefDto();
                ref.setContentType(type.name());
                ref.setContentId(contentKey);
                m.setShare(ref);
            }
            var sentMessage = messages.send(conversationId, sender, m);

            if (rtype.equals("USER")) recordDelivery(shareId, sender, r.id(), type, contentKey);
            // The share signal itself (public count, author, affinity, feed ranking) is counted where the card is sent
            // (MessageService, which every chat share goes through): once per person, per post, per day (ShareSignalService).
            if (rtype.equals("USER")) notifyRecipient(r.id(), sender, conversationId);
            return new RecipientResult(rtype, r.id(), request ? "REQUEST" : "SENT", conversationId, sentMessage.messageId());
        } catch (ak.dev.nibras.app.common.exception.AppException e) {
            String code = e.getErrorCode() == null ? "" : e.getErrorCode();
            String status = e.getStatus() == HttpStatus.TOO_MANY_REQUESTS ? "RATE_LIMITED"
                    : (e.getStatus() == HttpStatus.FORBIDDEN || code.contains("BLOCK") ? "NOT_ALLOWED" : "FAILED");
            return new RecipientResult(rtype, r.id(), status, null, null);
        } catch (Exception e) {
            log.warn("[SHARE] send to {} {} failed: {}", rtype, r.id(), e.toString());
            return new RecipientResult(rtype, r.id(), "FAILED", null, null);
        }
    }

    /** Record the delivery; true when it counts toward the public share count (not a repeat inside the dedupe window). */
    private boolean recordDelivery(UUID shareId, UUID sender, UUID recipient, ShareContentType type, UUID contentKey) {
        Integer recent = jdbc.queryForObject("""
                SELECT count(*) FROM share_deliveries WHERE sender_id = :s AND recipient_id = :r AND content_type = :t AND content_id = :c
                  AND counted AND created_at > LOCALTIMESTAMP - make_interval(mins => :m)
                """, new MapSqlParameterSource("s", sender).addValue("r", recipient).addValue("t", type.name())
                .addValue("c", contentKey).addValue("m", props.getDedupeMinutes()), Integer.class);
        boolean counted = recent == null || recent == 0;
        jdbc.update("INSERT INTO share_deliveries (id, share_id, sender_id, recipient_id, content_type, content_id, counted) VALUES (:id,:sh,:s,:r,:t,:c,:k)",
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("sh", shareId).addValue("s", sender).addValue("r", recipient)
                        .addValue("t", type.name()).addValue("c", contentKey).addValue("k", counted));
        return counted;
    }

    private void notifyRecipient(UUID recipient, UUID sender, UUID conversationId) {
        try {
            notifications.deliverAsync(new CassandraNotificationService.DeliverRequest(recipient, NotificationKind.SHARE_RECEIVED,
                    "New share", "Someone sent you something", sender, "Conversation", conversationId, "SHARE_RECEIVED:" + sender));
        } catch (Exception e) { log.debug("[SHARE] notify skipped: {}", e.getMessage()); }
    }

    private static List<Recipient> dedupe(List<Recipient> in) {
        if (in == null) return List.of();
        LinkedHashMap<String, Recipient> out = new LinkedHashMap<>();
        for (Recipient r : in) if (r != null && r.id() != null && r.type() != null) out.putIfAbsent(r.type().toUpperCase() + ":" + r.id(), r);
        return new ArrayList<>(out.values());
    }

    private Optional<SendResponse> storedResult(UUID sender, String key) {
        List<String> rows = jdbc.query("SELECT result_json FROM shares WHERE sender_id = :s AND idempotency_key = :k",
                Map.of("s", sender, "k", key), (rs, i) -> rs.getString(1));
        if (rows.isEmpty()) return Optional.empty();
        String j = rows.get(0);
        if (j == null) return Optional.of(new SendResponse(null, true, 0, 0, List.of()));
        try {
            SendResponse r = json.readValue(j, SendResponse.class);
            return Optional.of(new SendResponse(r.shareId(), true, r.sent(), r.total(), r.results()));
        } catch (Exception e) {
            return Optional.of(new SendResponse(null, true, 0, 0, List.of()));
        }
    }

    private String write(Object o) {
        try { return json.writeValueAsString(o); } catch (Exception e) { return null; }
    }

    // ── link / resolve / events ─────────────────────────────────────────────

    public LinkResponse link(UUID viewer, ShareContentType type, String id) {
        ShareableContent c = content.resolve(type, id, viewer);
        if (!c.found()) throw NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND_MSG);
        ShareMatrix.Options o = optionsFor(c, props.isQrEnabled());
        if (!c.available() || !o.shareable() || !o.allowed().copyLink())
            throw NscErrors.of(HttpStatus.FORBIDDEN, NscErrors.SHARE_LINK_NOT_ALLOWED, NscErrors.SHARE_LINK_NOT_ALLOWED_MSG);
        return switch (type) {
            case POST, REEL -> {
                var r = links.getOrCreate(type, c.id(), viewer);
                yield new LinkResponse(r.link().token(), links.urlOf(r.link()), r.created());
            }
            case PROFILE -> new LinkResponse(null, links.profileUrl(c.authorUsername()), false);
            case TAG -> new LinkResponse(null, links.tagUrl(c.tag()), false);
            case STORY -> throw NscErrors.of(HttpStatus.FORBIDDEN, NscErrors.SHARE_LINK_NOT_ALLOWED, NscErrors.SHARE_LINK_NOT_ALLOWED_MSG);
        };
    }

    /** Resolve a short link for THIS viewer (anonymous allowed). Throws 404 LINK_NOT_FOUND / 410 LINK_REVOKED. */
    public ResolveResponse resolve(String token, UUID viewer) {
        ShareLinkService.Link l = links.findByToken(token)
                .orElseThrow(() -> NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.LINK_NOT_FOUND, NscErrors.LINK_NOT_FOUND_MSG));
        if (l.revoked()) throw NscErrors.of(HttpStatus.GONE, NscErrors.LINK_REVOKED, NscErrors.LINK_REVOKED_MSG);
        ShareableContent c = content.resolve(l.type(), l.contentId(), viewer);
        if (!c.available()) throw NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.LINK_NOT_FOUND, NscErrors.LINK_NOT_FOUND_MSG);
        ResolveSummary summary = c.publicToAnyone()
                ? new ResolveSummary(c.authorUsername(), c.authorFullName(), c.caption(), c.thumbnailUrl(), c.aspectRatio()) : null;
        return new ResolveResponse(true, l.type().name(), l.contentId().toString(), ShareCardService.routeOf(l.type(), l.contentId()),
                links.urlOf(l), summary);
    }

    /** Feed ranking: counts a post put on a story (optional: absent in slices that do not load the feed). */
    private ak.dev.nibras.app.feed.social.ShareSignalService shareSignals;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShareSignals(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.feed.social.ShareSignalService shareSignals) { this.shareSignals = shareSignals; }

    public void event(UUID userId, String event, String type, String id, String channel, String source) {
        if (event == null || event.isBlank() || event.length() > 40) return;
        countStoryShare(userId, event, type, id);
        jdbc.update("INSERT INTO share_events (id, user_id, event, content_type, content_id, channel, source) VALUES (:i,:u,:e,:t,:c,:ch,:s)",
                new MapSqlParameterSource("i", UUID.randomUUID()).addValue("u", userId).addValue("e", event)
                        .addValue("t", trunc(type, 16)).addValue("c", trunc(id, 128)).addValue("ch", trunc(channel, 16)).addValue("s", trunc(source, 8)));
    }

    /**
     * "Add to story" has no server step of its own (the story is created through the story routes, with no link back to the
     * post), so the client's {@code share_story_started} event is the only record of it. It counts as a share only when the item
     * is a post or reel this person may see, may be put on a story, and is not their own (ShareSignalService de-duplicates).
     */
    private void countStoryShare(UUID userId, String event, String type, String id) {
        if (shareSignals == null || userId == null || !"share_story_started".equals(event)) return;
        try {
            ShareContentType t = ShareContentType.parse(type).orElse(null);
            if (t != ShareContentType.POST && t != ShareContentType.REEL) return;
            ShareableContent c = content.resolve(t, id, userId);
            if (!c.found() || !c.available() || c.viewerIsOwner() || !optionsFor(c, false).allowed().addToStory()) return;
            shareSignals.storyShared(userId, t.name(), c.id());
        } catch (Exception e) {
            log.debug("[SHARE] story share not counted: {}", e.getMessage());
        }
    }

    private static String trunc(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n)); }
}

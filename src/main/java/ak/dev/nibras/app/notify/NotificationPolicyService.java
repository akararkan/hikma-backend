package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.notify.NotificationDecision.Facts;
import ak.dev.nibras.app.notify.NotificationDecision.Outcome;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService.DeliverRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

/**
 * Gathers the {@link Facts} for one delivery and asks the pure {@link NotificationDecision} what to do. All I/O is
 * best-effort and degrades toward "deliver" except where the brief demands fail-closed (unapproved content).
 * Counters live in Redis; settings in {@link NotificationSettingsV2Service}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationPolicyService {

    public record Verdict(NotificationCatalogue type, Outcome outcome, NotificationSettingsV2Service.Resolved settings) {}

    private final NotificationSettingsV2Service settings;
    private final StringRedisTemplate redis;
    private final NamedParameterJdbcTemplate jdbc;
    private final PostByIdRepository posts;
    private final NotificationFeatureGuard guard;

    @Value("${nibras.notifications.cooldown-minutes:10}")     private int cooldownMinutes;
    @Value("${nibras.notifications.push-per-hour:10}")        private int perHour;
    @Value("${nibras.notifications.daily-cap:20}")            private int dailyCap;
    @Value("${nibras.notifications.dedupe-seconds:30}")       private int dedupeSeconds;

    /** @return null when v2 is switched off (the caller then behaves exactly as before). */
    public Verdict evaluate(DeliverRequest req, boolean aggregationWindowOpen) {
        if (!guard.notificationsEnabled()) return null;
        NotificationCatalogue type = NotificationCatalogue.forKind(req.kind().name());
        UUID user = req.userId();
        Instant now = Instant.now();

        NotificationSettingsV2Service.Resolved st;
        try { st = settings.resolve(user, type, now); }
        catch (Exception e) {                                   // settings unreadable ⇒ category defaults, deliver
            log.debug("[NOTIF] settings unreadable for {}: {}", user, e.getMessage());
            st = new NotificationSettingsV2Service.Resolved(type.defaultPush(), type.category().defaultInbox() || type.category().locked(),
                    "WHEN_UNLOCKED", "MESSAGES", false, false);
        }

        Facts f = new Facts(type,
                req.actorId() != null && req.actorId().equals(user),
                false,                                           // block is enforced by CassandraNotificationService.suppressed
                actorMuted(user, req.actorId()),
                conversationMuted(user, req),
                st.inbox(), st.push(),
                visible(user, req, type),
                false,                                           // presence: chat only notifies offline recipients upstream
                st.quietHours(), st.paused(),
                pushesLastHour(user, type), pushesToday(user),
                aggregationWindowOpen,
                aggregationWindowOpen && req.groupKey() != null && cooldownActive(user, req.groupKey()),
                duplicate(req));
        return new Verdict(type, NotificationDecision.decide(f, new NotificationDecision.Limits(perHour, dailyCap)), st);
    }

    /** Called once a push actually leaves the server: feeds the hourly/daily counters and the aggregation cool-down. */
    public void pushSent(UUID user, NotificationCatalogue type, String groupKey) {
        try {
            if (!type.exemptFromCaps()) {
                String hk = "notif:push:h:" + user + ":" + type.category() + ":" + (Instant.now().getEpochSecond() / 3600);
                redis.opsForValue().increment(hk);
                redis.expire(hk, Duration.ofHours(2));
                String dk = "notif:push:d:" + user + ":" + LocalDate.now(ZoneOffset.UTC);
                redis.opsForValue().increment(dk);
                redis.expire(dk, Duration.ofHours(30));
            }
            if (groupKey != null && type.aggregable()) {
                redis.opsForValue().set("notif:cool:" + user + ":" + groupKey, "1", Duration.ofMinutes(cooldownMinutes));
            }
        } catch (Exception e) { log.debug("[NOTIF] counters skipped: {}", e.getMessage()); }
    }

    // ── fact gatherers ──────────────────────────────────────────────────────

    private boolean actorMuted(UUID user, UUID actor) {
        try { return settings.isActorMuted(user, actor); } catch (Exception e) { return false; }
    }

    private boolean conversationMuted(UUID user, DeliverRequest req) {
        if (!"Conversation".equals(req.resourceType()) || req.resourceId() == null) return false;
        try {
            Integer n = jdbc.queryForObject("""
                    SELECT count(*) FROM conversation_members WHERE conversation_id = :c AND user_id = :u
                      AND muted_until IS NOT NULL AND muted_until > LOCALTIMESTAMP
                    """, Map.of("c", req.resourceId(), "u", user), Integer.class);
            return n != null && n > 0;
        } catch (Exception e) { return false; }
    }

    /** Never notify about pending, rejected or private-to-others content (brief §3.3 rule 5, §0.3 principle 5). */
    private boolean visible(UUID user, DeliverRequest req, NotificationCatalogue type) {
        if (req.resourceId() == null || req.resourceType() == null) return true;
        if (type == NotificationCatalogue.CONTENT_PUBLISHED || type == NotificationCatalogue.CONTENT_REVIEW) return true;   // owner-only types
        if (!req.resourceType().equals("Post") && !req.resourceType().equals("Reel")) return true;
        try {
            PostByIdEntity p = posts.findById(req.resourceId()).orElse(null);
            if (p == null) return true;                                   // deleted content ⇒ the calm "not available" screen on open
            boolean owner = req.userId().equals(p.getAuthorId());
            String status = p.getStatus() == null ? "PUBLISHED" : p.getStatus().toUpperCase();
            if (!status.equals("PUBLISHED") && !owner) return false;
            return owner || !"ONLY_ME".equalsIgnoreCase(p.getVisibility());
        } catch (Exception e) {
            log.debug("[NOTIF] visibility lookup failed, delivering: {}", e.getMessage());
            return true;
        }
    }

    private int pushesLastHour(UUID user, NotificationCatalogue type) {
        return counter("notif:push:h:" + user + ":" + type.category() + ":" + (Instant.now().getEpochSecond() / 3600));
    }

    private int pushesToday(UUID user) {
        return counter("notif:push:d:" + user + ":" + LocalDate.now(ZoneOffset.UTC));
    }

    private int counter(String key) {
        try { String v = redis.opsForValue().get(key); return v == null ? 0 : Integer.parseInt(v); } catch (Exception e) { return 0; }
    }

    private boolean cooldownActive(UUID user, String groupKey) {
        try { return Boolean.TRUE.equals(redis.hasKey("notif:cool:" + user + ":" + groupKey)); } catch (Exception e) { return false; }
    }

    /** Dedupe: the same (recipient, kind, actor, resource, group) inside a short window is the same event (retry). */
    private boolean duplicate(DeliverRequest req) {
        try {
            String raw = req.userId() + "|" + req.kind() + "|" + req.actorId() + "|" + req.resourceType() + "|" + req.resourceId() + "|" + req.groupKey() + "|" + java.util.Objects.hashCode(req.body());
            String key = "notif:dedupe:" + UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8));
            Boolean first = redis.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(dedupeSeconds));
            return Boolean.FALSE.equals(first);
        } catch (Exception e) { return false; }
    }

    static boolean isChat(NotificationKind k) { return k == NotificationKind.NEW_MESSAGE || k == NotificationKind.MESSAGE_MENTION; }
}

package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.settings.notification.entity.UserDnd;
import ak.dev.nibras.app.settings.notification.repository.UserDndRepository;
import ak.dev.nibras.app.settings.notification.service.DndEvaluator;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Category switches + preferences of the notification screen (brief §5). Quiet hours and "pause all push" reuse the
 * existing {@code user_dnd} row (so the legacy DND endpoint and this one always agree); everything else lives in the
 * new tables of migration 031. Unknown rows mean "the category default", so a brand-new user needs no seeding.
 */
@Service
@RequiredArgsConstructor
public class NotificationSettingsV2Service {

    public static final LocalDateTime FOREVER = LocalDateTime.of(9999, 12, 31, 0, 0);
    public static final Set<String> PREVIEW_MODES = Set.of("ALWAYS", "WHEN_UNLOCKED", "NEVER");
    public static final Set<String> BADGE_MODES = Set.of("MESSAGES", "ALL", "OFF");

    private final NamedParameterJdbcTemplate jdbc;
    private final UserDndRepository dndRepo;
    private final DndEvaluator dndEvaluator;

    // ── DTOs ────────────────────────────────────────────────────────────────

    public record CategoryView(String category, List<String> types, boolean push, boolean inbox, boolean locked) {}
    public record QuietHours(boolean enabled, String start, String end, String timeZone) {}
    public record Prefs(String previewMode, String appIconBadge, QuietHours quietHours, LocalDateTime pausedUntil, boolean emailEnabled) {}
    public record Document(List<CategoryView> categories, Prefs prefs) {}

    public record CategoryUpdate(String category, Boolean push, Boolean inbox) {}
    public record QuietHoursUpdate(Boolean enabled, String start, String end, String timeZone) {}
    public record PrefsUpdate(String previewMode, String appIconBadge, QuietHoursUpdate quietHours, Boolean emailEnabled) {}
    public record UpdateRequest(List<CategoryUpdate> categories, PrefsUpdate prefs) {}

    /** What the policy needs for ONE (recipient, type): resolved in one place so tests can stub it. */
    public record Resolved(boolean push, boolean inbox, String previewMode, String appIconBadge,
                           boolean paused, boolean quietHours) {}

    // ── reads ───────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Document get(UUID userId) {
        Map<String, boolean[]> stored = storedCategories(userId);
        List<CategoryView> cats = new ArrayList<>();
        for (NotificationSettingsCategory c : NotificationSettingsCategory.values()) {
            boolean[] s = stored.get(c.name());
            cats.add(new CategoryView(c.name(), c.types().stream().map(NotificationCatalogue::key).toList(),
                    c.locked() || (s != null ? s[0] : c.defaultPush()),
                    c.locked() || (s != null ? s[1] : c.defaultInbox()),
                    c.locked()));
        }
        return new Document(cats, prefs(userId));
    }

    @Transactional(readOnly = true)
    public Resolved resolve(UUID userId, NotificationCatalogue type, Instant now) {
        NotificationSettingsCategory c = type.category();
        boolean[] s = storedCategories(userId).get(c.name());
        boolean push = c.locked() || (s != null ? s[0] : c.defaultPush());
        boolean inbox = c.locked() || (s != null ? s[1] : c.defaultInbox());
        Prefs p = prefs(userId);
        UserDnd dnd = dndRepo.findById(userId).orElse(null);
        boolean paused = dnd != null && dnd.getMuteUntil() != null
                && now.atZone(zone(dnd.getTimezone())).toLocalDateTime().isBefore(dnd.getMuteUntil());
        boolean quiet = false;
        if (dnd != null && dnd.isEnabled()) {
            UserDnd window = UserDnd.builder().userId(userId).timezone(dnd.getTimezone()).enabled(true)
                    .startTime(dnd.getStartTime()).endTime(dnd.getEndTime()).daysMask(dnd.getDaysMask()).build();
            quiet = dndEvaluator.inQuietHours(window, now);
        }
        return new Resolved(push, inbox, p.previewMode(), p.appIconBadge(), paused, quiet);
    }

    // ── writes ──────────────────────────────────────────────────────────────

    @Transactional
    public Document update(UUID userId, UpdateRequest req) {
        if (req == null) throw bad();
        if (req.categories() != null) {
            for (CategoryUpdate u : req.categories()) {
                NotificationSettingsCategory c = NotificationSettingsCategory.parse(u.category()).orElseThrow(NotificationSettingsV2Service::bad);
                if (c.locked() && (Boolean.FALSE.equals(u.push()) || Boolean.FALSE.equals(u.inbox()))) {
                    throw NscErrors.of(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                            NscErrors.NOTIFICATION_CATEGORY_LOCKED, NscErrors.NOTIFICATION_CATEGORY_LOCKED_MSG);
                }
            }
            Map<String, boolean[]> stored = storedCategories(userId);
            for (CategoryUpdate u : req.categories()) {
                NotificationSettingsCategory c = NotificationSettingsCategory.parse(u.category()).orElseThrow(NotificationSettingsV2Service::bad);
                if (c.locked()) continue;
                boolean[] cur = stored.getOrDefault(c.name(), new boolean[]{c.defaultPush(), c.defaultInbox()});
                boolean push = u.push() != null ? u.push() : cur[0];
                boolean inbox = u.inbox() != null ? u.inbox() : cur[1];
                jdbc.update("""
                        INSERT INTO notification_category_settings (user_id, category, push_enabled, inbox_enabled, updated_at)
                        VALUES (:u, :c, :p, :i, LOCALTIMESTAMP)
                        ON CONFLICT (user_id, category) DO UPDATE
                          SET push_enabled = EXCLUDED.push_enabled, inbox_enabled = EXCLUDED.inbox_enabled, updated_at = LOCALTIMESTAMP
                        """, new MapSqlParameterSource("u", userId).addValue("c", c.name()).addValue("p", push).addValue("i", inbox));
            }
        }
        if (req.prefs() != null) updatePrefs(userId, req.prefs());
        return get(userId);
    }

    private void updatePrefs(UUID userId, PrefsUpdate u) {
        Prefs cur = prefs(userId);
        String preview = u.previewMode() == null ? cur.previewMode() : u.previewMode().trim().toUpperCase();
        String badge = u.appIconBadge() == null ? cur.appIconBadge() : u.appIconBadge().trim().toUpperCase();
        if (!PREVIEW_MODES.contains(preview) || !BADGE_MODES.contains(badge)) throw bad();
        boolean email = u.emailEnabled() == null ? cur.emailEnabled() : u.emailEnabled();
        jdbc.update("""
                INSERT INTO notification_prefs (user_id, preview_mode, app_icon_badge, email_enabled, updated_at)
                VALUES (:u, :p, :b, :e, LOCALTIMESTAMP)
                ON CONFLICT (user_id) DO UPDATE SET preview_mode = EXCLUDED.preview_mode,
                  app_icon_badge = EXCLUDED.app_icon_badge, email_enabled = EXCLUDED.email_enabled, updated_at = LOCALTIMESTAMP
                """, new MapSqlParameterSource("u", userId).addValue("p", preview).addValue("b", badge).addValue("e", email));

        QuietHoursUpdate q = u.quietHours();
        if (q != null) {
            UserDnd dnd = dndRepo.findById(userId).orElseGet(() -> UserDnd.builder().userId(userId).timezone("UTC").build());
            if (q.timeZone() != null && !q.timeZone().isBlank()) {
                try { ZoneId.of(q.timeZone()); } catch (Exception e) { throw bad(); }
                dnd.setTimezone(q.timeZone());
            }
            try {
                if (q.start() != null) dnd.setStartTime(LocalTime.parse(q.start().trim()));
                if (q.end() != null) dnd.setEndTime(LocalTime.parse(q.end().trim()));
            } catch (Exception e) { throw bad(); }
            if (q.enabled() != null) dnd.setEnabled(q.enabled());
            if (dnd.isEnabled() && (dnd.getStartTime() == null || dnd.getEndTime() == null)) throw bad();
            dndRepo.save(dnd);
        }
    }

    /** Pause all push: 1H, 8H, TOMORROW (next local 07:00), INDEFINITE, OFF. Returns the new "paused until" (null = off). */
    @Transactional
    public LocalDateTime pause(UUID userId, String duration, Instant now) {
        UserDnd dnd = dndRepo.findById(userId).orElseGet(() -> UserDnd.builder().userId(userId).timezone("UTC").build());
        ZoneId z = zone(dnd.getTimezone());
        LocalDateTime local = now.atZone(z).toLocalDateTime();
        LocalDateTime until = switch (duration == null ? "" : duration.trim().toUpperCase()) {
            case "1H" -> local.plusHours(1);
            case "8H" -> local.plusHours(8);
            case "TOMORROW" -> local.toLocalDate().plusDays(1).atTime(7, 0);
            case "INDEFINITE" -> FOREVER;
            case "OFF" -> null;
            default -> throw bad();
        };
        dnd.setMuteUntil(until);
        dndRepo.save(dnd);
        return until;
    }

    // ── muted actors ────────────────────────────────────────────────────────

    public record MutedActor(UUID userId, String username, String fullName, String profileImage, LocalDateTime mutedAt) {}

    @Transactional(readOnly = true)
    public List<MutedActor> mutedActors(UUID userId) {
        return jdbc.query("""
                SELECT m.actor_id, u.username, trim(coalesce(u.fname,'') || ' ' || coalesce(u.lname,'')) AS full_name,
                       p.avatar_url, m.created_at
                FROM notification_muted_actors m JOIN users u ON u.id = m.actor_id
                LEFT JOIN user_profiles p ON p.user_id = u.id
                WHERE m.user_id = :u ORDER BY m.created_at DESC
                """, Map.of("u", userId), (rs, i) -> new MutedActor(rs.getObject("actor_id", UUID.class), rs.getString("username"),
                rs.getString("full_name"), rs.getString("avatar_url"), rs.getTimestamp("created_at").toLocalDateTime()));
    }

    @Transactional
    public void muteActor(UUID userId, UUID actorId) {
        if (actorId == null || actorId.equals(userId)) throw bad();
        jdbc.update("INSERT INTO notification_muted_actors (user_id, actor_id) VALUES (:u, :a) ON CONFLICT DO NOTHING",
                Map.of("u", userId, "a", actorId));
    }

    @Transactional
    public void unmuteActor(UUID userId, UUID actorId) {
        jdbc.update("DELETE FROM notification_muted_actors WHERE user_id = :u AND actor_id = :a", Map.of("u", userId, "a", actorId));
    }

    public boolean isActorMuted(UUID userId, UUID actorId) {
        if (actorId == null) return false;
        Integer n = jdbc.queryForObject("SELECT count(*) FROM notification_muted_actors WHERE user_id = :u AND actor_id = :a",
                Map.of("u", userId, "a", actorId), Integer.class);
        return n != null && n > 0;
    }

    // ── internals ───────────────────────────────────────────────────────────

    private Map<String, boolean[]> storedCategories(UUID userId) {
        Map<String, boolean[]> out = new HashMap<>();
        jdbc.query("SELECT category, push_enabled, inbox_enabled FROM notification_category_settings WHERE user_id = :u",
                Map.of("u", userId), rs -> { out.put(rs.getString(1), new boolean[]{rs.getBoolean(2), rs.getBoolean(3)}); });
        return out;
    }

    private Prefs prefs(UUID userId) {
        String preview = "WHEN_UNLOCKED", badge = "MESSAGES";
        boolean email = false;
        List<Object[]> rows = jdbc.query("SELECT preview_mode, app_icon_badge, email_enabled FROM notification_prefs WHERE user_id = :u",
                Map.of("u", userId), (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getBoolean(3)});
        if (!rows.isEmpty()) { preview = (String) rows.get(0)[0]; badge = (String) rows.get(0)[1]; email = (Boolean) rows.get(0)[2]; }
        UserDnd dnd = dndRepo.findById(userId).orElse(null);
        QuietHours q = dnd == null ? new QuietHours(false, "22:00", "07:00", "UTC")
                : new QuietHours(dnd.isEnabled(), dnd.getStartTime() == null ? "22:00" : dnd.getStartTime().toString(),
                dnd.getEndTime() == null ? "07:00" : dnd.getEndTime().toString(), dnd.getTimezone());
        LocalDateTime paused = dnd == null ? null : dnd.getMuteUntil();
        if (paused != null && paused.isBefore(LocalDateTime.now(ZoneOffset.UTC).minusDays(1))) paused = null;
        return new Prefs(preview, badge, q, paused, email);
    }

    private static ZoneId zone(String tz) {
        try { return tz == null || tz.isBlank() ? ZoneId.of("UTC") : ZoneId.of(tz); } catch (Exception e) { return ZoneId.of("UTC"); }
    }

    private static RuntimeException bad() {
        return NscErrors.badRequest(NscErrors.NOTIFICATION_SETTINGS_INVALID, NscErrors.NOTIFICATION_SETTINGS_INVALID_MSG);
    }
}

package ak.dev.nibras.app.settings.notification.push;

import ak.dev.nibras.app.common.notification.NotificationDeepLinks;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.settings.notification.entity.PushToken;
import ak.dev.nibras.app.settings.notification.enums.NotificationChannel;
import ak.dev.nibras.app.settings.notification.repository.PushTokenRepository;
import ak.dev.nibras.app.settings.notification.repository.UserDndRepository;
import ak.dev.nibras.app.settings.notification.service.DndEvaluator;
import ak.dev.nibras.app.settings.notification.service.NotificationPrefResolver;
import ak.dev.nibras.app.settings.notification.service.PushTokenService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The delivery-pipeline seam for mobile push (spec §8): per recipient, check
 * {@link NotificationPrefResolver#isEnabled} on the PUSH channel → unless the
 * kind bypasses, drop inside {@link DndEvaluator#inQuietHours} → fan out one
 * message to every registered token → delete the tokens the provider reported
 * as no longer registered (token hygiene).
 *
 * <p>Block/mute/self-suppression have already happened upstream in
 * {@code CassandraNotificationService} — this bean only ever sees events that
 * earned an inbox row. The payload carries the same {@code href} grammar the
 * inbox rows use ({@link NotificationDeepLinks}), so the client routes a push
 * tap and an inbox tap through one mapping.</p>
 *
 * <p>Android channel ids are a contract with the mobile client, which creates
 * the channels (and picks per-channel sounds) on its side: {@code default_v2}
 * for general notifications, {@code messages_v2} for chat.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PushNotifier {

    public static final String CHANNEL_DEFAULT  = "default_v2";
    public static final String CHANNEL_MESSAGES = "messages_v2";

    private final PushSender               pushSender;
    private final PushTokenRepository      tokenRepo;
    private final PushTokenService         tokenService;
    private final NotificationPrefResolver prefResolver;
    private final DndEvaluator             dndEvaluator;
    private final UserDndRepository        dndRepo;

    /**
     * Pipeline entry — one push per notification event, gated by the
     * preference matrix and the DND window (spec §8: quiet hours drop the
     * push; the inbox row and SSE frame were already delivered). Async so the
     * provider round-trip never blocks the originating write.
     *
     * @param unreadCount the recipient's unread badge count when the caller
     *                    already knows it, else null (never invented here)
     */
    @Async
    public void deliver(UUID userId, NotificationKind kind, String title, String body,
                        String resourceType, UUID resourceId, Long unreadCount) {
        try {
            String eventType = kind.name();
            if (!prefResolver.isEnabled(userId, eventType, NotificationChannel.PUSH)) {
                log.info("[PUSH] {} → user {} skipped: PUSH disabled by preference", eventType, userId);
                return;
            }
            if (!prefResolver.bypassesDnd(eventType)
                    && dndEvaluator.inQuietHours(dndRepo.findById(userId).orElse(null), Instant.now())) {
                log.info("[PUSH] {} → user {} skipped: quiet hours (DND)", eventType, userId);
                return;
            }
            Map<String, String> data = new HashMap<>();
            data.put("type", eventType);
            if (resourceType != null) data.put("resourceType", resourceType);
            if (resourceId != null)   data.put("resourceId", resourceId.toString());
            String href = NotificationDeepLinks.deepLinkOf(resourceType, resourceId);
            if (href != null) data.put("href", href);

            dispatch(userId, title, body, data, channelFor(kind),
                    unreadCount == null ? null : unreadCount.intValue());
        } catch (Exception e) {
            log.debug("[PUSH] deliver {} → user {} skipped: {}", kind, userId, e.getMessage());
        }
    }

    /**
     * A suggestions-and-follows push (docs/suggestions/BRIEF.md §6). The caller's own rules already said "send"; this
     * still obeys the user's push switch for {@code prefKind} (when given) and the account's Do Not Disturb, like
     * {@link #deliver}. {@code type} goes into the payload, {@code href} is where a tap opens. Runs on the caller's
     * thread. False when skipped or failed. Never logs the user, the text or the link.
     */
    public boolean deliverLink(UUID userId, NotificationKind prefKind, String type, String title, String body, String href) {
        try {
            if (prefKind != null && !prefResolver.isEnabled(userId, prefKind.name(), NotificationChannel.PUSH)) return false;
            String dndType = prefKind == null ? type : prefKind.name();
            if (!prefResolver.bypassesDnd(dndType)
                    && dndEvaluator.inQuietHours(dndRepo.findById(userId).orElse(null), Instant.now())) return false;
            Map<String, String> data = new HashMap<>();
            data.put("type", type);
            if (href != null) data.put("href", href);
            dispatch(userId, title, body, data, CHANNEL_DEFAULT, null);
            return true;
        } catch (Exception e) {
            log.debug("[PUSH] link push {} skipped: {}", type, e.getClass().getSimpleName());
            return false;
        }
    }

    // ── Notifications v2 (docs/notifications/NOTIFICATIONS_SHARE_CHAT_CONTRACT.md §4) ───────

    /** One v2 push job: the policy already said "send"; this renders per-device-locale text and builds the payload. */
    public record V2Job(UUID userId, NotificationKind kind, ak.dev.nibras.app.notify.NotificationCatalogue type,
                        UUID notificationId, String groupKey, String title, String body, String resourceType, UUID resourceId,
                        String actorName, long actorCount, String previewMode, boolean silent, Long unread) {}

    /** @return true when at least one device was handed a push (so the caller counts it against the caps) */
    @Async
    public void deliverV2(V2Job j, java.util.function.Consumer<Boolean> sentCallback) {
        boolean any = false;
        try {
            if (!prefResolver.isEnabled(j.userId(), j.kind().name(), NotificationChannel.PUSH)) {   // legacy event×channel matrix
                log.info("[PUSH] {} → user {} skipped: legacy matrix PUSH off", j.kind(), j.userId());
                return;
            }
            List<PushToken> tokens = tokenRepo.findByUserId(j.userId()).stream().filter(t -> t.getDisabledAt() == null).toList();
            if (tokens.isEmpty()) return;
            String route = ak.dev.nibras.app.notify.NotificationRoutes.of(j.kind().name(), j.resourceType(), j.resourceId());
            Map<String, List<PushToken>> byLang = new java.util.LinkedHashMap<>();
            for (PushToken t : tokens) byLang.computeIfAbsent(ak.dev.nibras.app.notify.PluralRules.lang(t.getLocale()), k -> new java.util.ArrayList<>()).add(t);
            for (Map.Entry<String, List<PushToken>> e : byLang.entrySet()) {
                String lang = e.getKey();
                String title = j.title(), body = j.body();
                if ("NEVER".equals(j.previewMode())) {
                    title = "Nibras";
                    body = ak.dev.nibras.app.notify.NotificationTextRenderer.generic(j.type(), lang);
                } else {
                    String text = ak.dev.nibras.app.notify.NotificationTextRenderer.render(j.type(),
                            j.actorName() == null ? List.of() : List.of(j.actorName()), j.actorCount(),
                            ak.dev.nibras.app.notify.NotificationRoutes.nounOf(j.resourceType()), lang);
                    if (text != null) { title = "Nibras"; body = text.replace("\u2068", "").replace("\u2069", ""); }
                }
                Map<String, String> data = new HashMap<>();
                data.put("type", j.kind().name());
                data.put("typeKey", j.type().key());
                if (j.notificationId() != null) data.put("notificationId", j.notificationId().toString());
                if (route != null) data.put("route", route);
                if (j.groupKey() != null) data.put("groupKey", j.groupKey());
                if (j.resourceType() != null) data.put("resourceType", j.resourceType());
                if (j.resourceId() != null) data.put("resourceId", j.resourceId().toString());
                String href = NotificationDeepLinks.deepLinkOf(j.resourceType(), j.resourceId());
                if (href != null) data.put("href", href);
                data.put("previewMode", j.previewMode() == null ? "WHEN_UNLOCKED" : j.previewMode());
                if (j.silent()) data.put("silent", "1");
                List<PushToken> dead = pushSender.sendAll(e.getValue(), title, body, data, channelFor(j.kind()),
                        j.unread() == null ? null : j.unread().intValue());
                any = any || dead.size() < e.getValue().size();
                for (PushToken t : dead) {
                    try { tokenService.deleteByToken(t.getToken()); } catch (Exception ex) { log.debug("[PUSH] prune failed: {}", ex.getMessage()); }
                }
            }
        } catch (Exception ex) {
            log.debug("[PUSH] v2 deliver {} → user {} skipped: {}", j.kind(), j.userId(), ex.getMessage());
        } finally {
            if (sentCallback != null) sentCallback.accept(any);
        }
    }

    // ── internals ──────────────────────────────────────────────────────────

    private void dispatch(UUID userId, String title, String body,
                          Map<String, String> data, String channelId, Integer badge) {
        List<PushToken> tokens = tokenRepo.findByUserId(userId);
        if (tokens.isEmpty()) return;
        List<PushToken> dead = pushSender.sendAll(tokens, title, body, data, channelId, badge);
        for (PushToken t : dead) {
            try {
                tokenService.deleteByToken(t.getToken());
                log.info("[PUSH] pruned unregistered token for user {} ({})",
                        userId, t.getPlatform());
            } catch (Exception e) {
                log.debug("[PUSH] token prune failed: {}", e.getMessage());
            }
        }
    }

    /** Kind → Android channel: chat/message kinds ring the messages channel,
     *  everything else default. */
    private static String channelFor(NotificationKind kind) {
        return switch (kind) {
            case NEW_MESSAGE, MESSAGE_REQUEST, MESSAGE_MENTION -> CHANNEL_MESSAGES;
            default -> CHANNEL_DEFAULT;
        };
    }
}

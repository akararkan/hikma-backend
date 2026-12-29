package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * View-once photos and voice messages (spec §8 P2).
 *
 * <ul>
 *   <li>The sender marks the send {@code viewOnce}; only ONE IMAGE or VOICE attachment may ride on it.</li>
 *   <li>The message never carries the bytes' address: {@code storageKey}/{@code url}/thumbnail are null for everyone,
 *       and the generic signed-URL endpoints refuse a view-once attachment.</li>
 *   <li>A recipient opens it through {@link #open}: once per person (the {@code chat_view_once_opens} primary key is
 *       the rule), within the open window, while still a member — and gets ONE short-lived storage URL.</li>
 *   <li>When every recipient has opened it, or the window closes, the attachment is DELETED and its object purged
 *       after the usual safety delay.</li>
 *   <li>It cannot be forwarded. The sender cannot re-open it either (WhatsApp semantics).</li>
 * </ul>
 * Honest limits (clients must say so): a screenshot or another camera cannot be prevented.
 */
@Slf4j
@Service
public class ViewOnceService {

    public record OpenResult(UUID attachmentId, String url, Instant expiresAt, String kind, String mime,
                             Integer durationMs, String waveform, Integer width, Integer height) {}

    private final ChatExtrasProperties extras;
    private final ChatMediaProperties media;
    private final ChatAttachmentStore store;
    private final ChatMembershipGuard guard;
    private final ConversationMemberRepository members;
    private final S3StorageService storage;
    private final ChatRealtimeBroadcaster broadcaster;
    private final MeterRegistry meters;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public ViewOnceService(ChatExtrasProperties extras, ChatMediaProperties media, ChatAttachmentStore store,
                           ChatMembershipGuard guard, ConversationMemberRepository members, S3StorageService storage,
                           ChatRealtimeBroadcaster broadcaster, MeterRegistry meters) {
        this(extras, media, store, guard, members, storage, broadcaster, meters, Clock.systemUTC());
    }

    ViewOnceService(ChatExtrasProperties extras, ChatMediaProperties media, ChatAttachmentStore store,
                    ChatMembershipGuard guard, ConversationMemberRepository members, S3StorageService storage,
                    ChatRealtimeBroadcaster broadcaster, MeterRegistry meters, Clock clock) {
        this.extras = extras; this.media = media; this.store = store; this.guard = guard; this.members = members;
        this.storage = storage; this.broadcaster = broadcaster; this.meters = meters; this.clock = clock;
    }

    // ── send ────────────────────────────────────────────────────────────────

    /**
     * Called by the send path with the already-validated READY attachments (owned by the sender, in this
     * conversation, not yet sent). Marks them view-once, moves the object to the private prefix when the storage can,
     * and returns the refreshed rows so the message is built from them.
     */
    public List<ChatAttachment> prepare(UUID senderId, UUID conversationId, List<ChatAttachment> rows) {
        if (!extras.getViewOnce().isEnabled()) {
            throw new AppException("This feature is not available right now.", HttpStatus.NOT_FOUND, ChatFeature.CODE,
                    Map.of("feature", "VIEW_ONCE", "i18nKey", "chat.feature.disabled"));
        }
        if (rows == null || rows.size() != 1 || !ChatAttachment.viewOnceAllowed(rows.get(0).kind())) {
            throw bad("VIEW_ONCE_KIND", "Only one photo or voice message can be sent as view once.", "chat.view_once.kind");
        }
        ChatMembershipGuard.Access access = guard.requireSender(conversationId, senderId);
        if (access.inMessageRequest()) {
            // A stranger's first contact is restricted (spec §4.4 rule 7): no view-once there.
            throw bad("VIEW_ONCE_NOT_IN_REQUESTS", "View-once messages can't be sent until the request is accepted.", "chat.view_once.request");
        }
        ChatAttachment a = rows.get(0);
        Instant exp = clock.instant().plus(Duration.ofDays(extras.getViewOnce().getOpenWindowDays()));
        if (store.markViewOnce(List.of(a.id()), senderId, exp) != 1) {
            throw bad("CHAT_ATTACHMENT_NOT_READY", "An attachment is not ready to send.", "chat.upload.not_ready");
        }
        moveToPrivate(a);
        meters.counter("chat.view_once", "event", "sent", "kind", a.kind().name()).increment();
        return List.of(store.find(a.id()).orElse(a));
    }

    /**
     * Copies the object under the private prefix (which the media proxy never serves) and removes the original, so
     * no URL that ever existed for the upload keeps working. A storage that cannot move objects keeps the key —
     * the message still never exposes it (documented limit).
     */
    void moveToPrivate(ChatAttachment a) {
        String key = a.storageKey();
        if (key == null || key.startsWith(extras.getViewOnce().getPrivatePrefix())) return;
        try {
            if (!storage.supportsObjectMove()) return;
            String ext = "";
            int dot = key.lastIndexOf('.');
            if (dot > key.lastIndexOf('/') && dot >= 0 && key.length() - dot <= 6) ext = key.substring(dot);
            String target = extras.getViewOnce().getPrivatePrefix() + "view-once/" + a.id() + ext;
            storage.copyObject(key, target);
            if (store.moveKey(a.id(), key, target)) {
                if (store.countOtherLiveReferences(key, a.id()) == 0) storage.delete(key);
            }
        } catch (RuntimeException e) {
            log.warn("[CHAT-VIEW-ONCE] could not move {} to the private prefix (key kept, never exposed): {}", a.id(), e.toString());
        }
    }

    // ── open ────────────────────────────────────────────────────────────────

    public OpenResult open(UUID userId, UUID attachmentId) {
        ChatAttachment a = store.find(attachmentId).orElseThrow(() -> notFound(attachmentId));
        if (!a.viewOnce() || a.messageId() == null) throw notFound(attachmentId);
        if (!guard.canView(a.conversationId(), userId)) throw notFound(attachmentId);   // never reveal that it exists
        if (a.isOwnedBy(userId)) {
            throw new AppException("You sent this view-once message; it can't be opened again.", HttpStatus.FORBIDDEN,
                    "VIEW_ONCE_SENDER", Map.of("i18nKey", "chat.view_once.sender"));
        }
        if (a.state() != AttachmentState.READY || a.storageKey() == null || expired(a)) {
            throw gone("VIEW_ONCE_EXPIRED", "This view-once message has expired.", "chat.view_once.expired");
        }
        if (!store.recordViewOnceOpen(a.id(), userId)) {
            throw gone("VIEW_ONCE_ALREADY_OPENED", "You've already opened this view-once message.", "chat.view_once.opened");
        }
        int ttl = extras.getViewOnce().getOpenUrlTtlSeconds();
        String url = storage.getPreSignedUrl(a.storageKey(), Math.max(1, (ttl + 59) / 60));
        meters.counter("chat.view_once", "event", "opened", "kind", a.kind().name()).increment();

        boolean allOpened = allRecipientsOpened(a);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("attachmentId", a.id());
        p.put("messageId", a.messageId());
        p.put("userId", userId);
        p.put("allOpened", allOpened);
        try {
            broadcaster.broadcastTo(a.uploaderId(), ChatRealtimeEvent.builder()
                    .eventType(ChatRealtimeEventType.VIEW_ONCE_OPENED).conversationId(a.conversationId())
                    .messageId(a.messageId()).payload(p).build());
        } catch (RuntimeException e) {
            log.debug("[CHAT-VIEW-ONCE] opened event failed: {}", e.toString());
        }
        if (allOpened) retire(a);
        return new OpenResult(a.id(), url, clock.instant().plusSeconds(ttl), a.kind().name(), a.mimeType(), a.durationMs(),
                a.waveform() == null ? null : Base64.getEncoder().encodeToString(a.waveform()), a.width(), a.height());
    }

    /** Every current recipient (members who can read, minus the sender) has opened it. */
    boolean allRecipientsOpened(ChatAttachment a) {
        List<UUID> recipients = new ArrayList<>(members.findActiveMemberIds(a.conversationId()));
        recipients.remove(a.uploaderId());
        if (recipients.isEmpty()) return false;
        int opened = store.openCounts(List.of(a.id())).getOrDefault(a.id(), 0);
        return opened >= recipients.size();
    }

    boolean expired(ChatAttachment a) {
        return a.viewOnceExpiresAt() != null && !a.viewOnceExpiresAt().toInstant().isAfter(clock.instant());
    }

    private void retire(ChatAttachment a) {
        // A short grace so the URL just handed out still works; then the usual purge.
        int grace = Math.max(media.getAttachments().getPurgeDelayMinutes(), 1);
        if (store.markDeleted(a.id(), clock.instant().plus(Duration.ofMinutes(grace)))) {
            meters.counter("chat.view_once", "event", "retired").increment();
        }
    }

    // ── state for message responses ─────────────────────────────────────────

    /** The caller's view of each view-once attachment in {@code rows}: AVAILABLE | OPENED | EXPIRED, or SENT | OPENED (at least one recipient opened it) for the sender. */
    public Map<UUID, String> statusFor(UUID viewerId, List<ChatAttachment> rows) {
        Map<UUID, String> out = new LinkedHashMap<>();
        List<UUID> ids = rows.stream().filter(ChatAttachment::viewOnce).map(ChatAttachment::id).toList();
        if (ids.isEmpty()) return out;
        java.util.Set<UUID> mine = store.openedBy(viewerId, ids);
        List<UUID> sent = rows.stream().filter(r -> r.viewOnce() && r.isOwnedBy(viewerId)).map(ChatAttachment::id).toList();
        Map<UUID, Integer> opens = sent.isEmpty() ? Map.of() : store.openCounts(sent);
        for (ChatAttachment a : rows) {
            if (!a.viewOnce()) continue;
            if (a.isOwnedBy(viewerId)) {
                out.put(a.id(), opens.getOrDefault(a.id(), 0) > 0 ? "OPENED" : "SENT");
            } else if (mine.contains(a.id())) {
                out.put(a.id(), "OPENED");
            } else if (a.state() != AttachmentState.READY || expired(a)) {
                out.put(a.id(), "EXPIRED");
            } else {
                out.put(a.id(), "AVAILABLE");
            }
        }
        return out;
    }

    // ── housekeeping ────────────────────────────────────────────────────────

    @Scheduled(fixedDelay = 300_000L, initialDelay = 120_000L)
    public void sweepExpired() {
        if (!extras.getViewOnce().isEnabled()) return;
        try {
            int n = 0;
            for (ChatAttachment a : store.findViewOnceExpired(clock.instant(), 200)) {
                if (store.markDeleted(a.id(), clock.instant().plus(Duration.ofMinutes(media.getAttachments().getPurgeDelayMinutes())))) n++;
            }
            if (n > 0) log.info("[CHAT-VIEW-ONCE] {} expired view-once attachment(s) retired", n);
        } catch (RuntimeException e) {
            log.warn("[CHAT-VIEW-ONCE] expiry sweep failed: {}", e.toString());
        }
    }

    private static ResourceNotFoundException notFound(UUID id) { return new ResourceNotFoundException("Attachment", "id", id); }

    private static BadRequestException bad(String code, String message, String i18nKey) {
        return new BadRequestException(message, code, Map.of("i18nKey", i18nKey));
    }

    private static AppException gone(String code, String message, String i18nKey) {
        return new AppException(message, HttpStatus.GONE, code, Map.of("i18nKey", i18nKey));
    }
}

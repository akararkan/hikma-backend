package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.cassandra.entity.MediaRef;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.location.LiveLocationService;
import ak.dev.nibras.app.chat.location.LocationPayloads;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The seam between the existing {@code MessageService} and the CH1 features. {@code MessageService} calls these few
 * methods at the points where a message is built, deleted or forwarded; everything else about attachments, voice
 * and location lives in this package tree. With every flag off each method is a no-op and a send behaves exactly as
 * it did before.
 */
@Slf4j
@Component
public class ChatMediaHooks {

    /** Result of {@link #prepare}: what to store on the message. {@code refs == null} means "use the legacy build". */
    public record Prepared(List<MediaRef> refs, List<ChatAttachment> attachments, MessageType typeOverride) {
        static final Prepared NONE = new Prepared(null, List.of(), null);
        public boolean usesAttachments() { return !attachments.isEmpty(); }
    }

    private static final ThreadLocal<UUID> LIVE_SESSION = new ThreadLocal<>();

    /** Held by {@code LiveLocationService.start} around its internal send: only it may create a LIVE_LOCATION message. */
    public static final class LiveScope implements AutoCloseable {
        private LiveScope(UUID id) { LIVE_SESSION.set(id); }
        @Override public void close() { LIVE_SESSION.remove(); }
    }

    public static LiveScope liveScope(UUID sessionId) { return new LiveScope(sessionId); }

    private final ChatMediaProperties props;
    private final ChatAttachmentService attachments;
    private final ChatAttachmentStore store;
    private final S3StorageService storage;
    private final MediaAssetRepository assets;
    private final LiveLocationService live;
    private final ViewOnceService viewOnce;

    public ChatMediaHooks(ChatMediaProperties props, ChatAttachmentService attachments, ChatAttachmentStore store,
                          S3StorageService storage, MediaAssetRepository assets, @Lazy LiveLocationService live,
                          @Lazy ViewOnceService viewOnce) {
        this.props = props; this.attachments = attachments; this.store = store; this.storage = storage; this.assets = assets; this.live = live;
        this.viewOnce = viewOnce;
    }

    // ── send: media ─────────────────────────────────────────────────────────

    public Prepared prepare(UUID senderId, UUID conversationId, SendMessageRequest req, long messageId, int disappearingSeconds) {
        List<MediaRefDto> dtos = req.getMedia();
        boolean anyId = dtos != null && dtos.stream().anyMatch(d -> d.getAttachmentId() != null);
        boolean allId = dtos != null && !dtos.isEmpty() && dtos.stream().allMatch(d -> d.getAttachmentId() != null);
        // BF1: view-once needs exactly one UPLOADED photo / voice — never silently degrade to a normal message.
        if (req.isViewOnce() && !allId) {
            throw bad("VIEW_ONCE_KIND", "Only one photo or voice message can be sent as view once.", "chat.view_once.kind");
        }
        if (dtos == null || dtos.isEmpty()) return Prepared.NONE;
        if (anyId && !allId) throw bad("CHAT_MEDIA_MIXED_REFS", "Send either uploaded attachments or media references, not both.", "chat.upload.mixed");

        if (!anyId) {
            for (MediaRefDto d : dtos) {                                        // the shape the old @NotBlank used to guarantee
                if (d.getKind() == null || d.getKind().isBlank()) throw new BadRequestException(ChatMessages.VAL_MEDIA_KIND_REQUIRED);
                if (d.getStorageKey() == null || d.getStorageKey().isBlank()) throw new BadRequestException(ChatMessages.VAL_STORAGE_KEY_REQUIRED);
            }
            if (!props.getFlags().isAttachments()) return Prepared.NONE;       // exactly the legacy behaviour
            enforceLegacyPolicy(senderId, dtos);
            return Prepared.NONE;
        }

        ChatFeature.ATTACHMENTS.require(props);
        List<ChatAttachment> rows = attachments.resolveForSend(senderId, conversationId,
                dtos.stream().map(MediaRefDto::getAttachmentId).toList(), req.getBody());
        if (req.isViewOnce()) rows = viewOnce.prepare(senderId, conversationId, rows);
        if (!attachments.linkToMessage(rows, messageId, senderId, conversationId, disappearingSeconds)) {
            throw bad("CHAT_ATTACHMENT_NOT_READY", "An attachment is not ready to send.", "chat.upload.not_ready");
        }
        List<MediaRef> refs = new ArrayList<>(rows.size());
        for (ChatAttachment a : rows) refs.add(toRef(a));
        MessageType override = req.getType() == null || req.getType() == MessageType.TEXT ? rows.get(0).kind().messageType() : null;
        return new Prepared(refs, rows, override);
    }

    /** A send failed after linking: let the sender try again. */
    public void unlink(long messageId) {
        try { store.unlinkMessage(messageId); } catch (RuntimeException e) { log.debug("[CHAT-ATT] unlink skipped"); }
    }

    private void enforceLegacyPolicy(UUID senderId, List<MediaRefDto> dtos) {
        String mode = props.getAttachments().getLegacyRefs();
        if ("ALLOW".equals(mode)) return;
        if ("DENY".equals(mode)) throw bad("CHAT_ATTACHMENT_REQUIRED", "Upload the file first, then send it.", "chat.upload.required");
        // OWNED_OR_UNKNOWN: a key that belongs to another user's media asset can never be attached to MY message.
        for (MediaRefDto d : dtos) {
            for (String key : new String[] {d.getStorageKey(), d.getThumbnailKey()}) {
                UUID assetId = MediaIngestService.assetIdFromKey(key);
                if (assetId == null) continue;                                   // not an asset key: cannot be judged here
                Optional<MediaAsset> asset = assets.findById(assetId);
                if (asset.isPresent() && !senderId.equals(asset.get().getOwnerId())) {
                    throw new ForbiddenException(ChatMessages.ACCESS_FORBIDDEN, ChatMessages.ACCESS_FORBIDDEN);
                }
            }
        }
    }

    private MediaRef toRef(ChatAttachment a) {
        String kind = switch (a.kind()) {
            case AUDIO_FILE -> "AUDIO";
            default -> a.kind().name();
        };
        return MediaRef.builder()
                .kind(kind).storageKey(a.storageKey()).url(publicUrl(a.storageKey()))
                .thumbnailKey(a.thumbnailKey()).thumbnailUrl(publicUrl(a.thumbnailKey()))
                .mime(a.mimeType()).bytes(a.sizeBytes() == null ? a.declaredSizeBytes() : a.sizeBytes())
                .width(a.width()).height(a.height()).durationMs(a.durationMs())
                .waveform(a.waveform() == null ? null : Base64.getEncoder().encodeToString(a.waveform()))
                .fileName(a.displayName())
                .attachmentId(a.id())
                .viewOnce(a.viewOnce() ? Boolean.TRUE : null)
                .build();
    }

    private String publicUrl(String key) {
        if (key == null) return null;
        try { return storage.getPublicUrl(key); } catch (RuntimeException e) { return null; }
    }

    // ── send: location ──────────────────────────────────────────────────────

    /**
     * Returns the payload to store for a LOCATION / LIVE_LOCATION message (or {@code in} untouched for other types).
     * A static pin is validated and normalised; a live handle may only come from {@code LiveLocationService}.
     */
    public LocationDto prepareLocation(MessageType type, LocationDto in) {
        if (type == MessageType.LIVE_LOCATION) {
            ChatFeature.LIVE_LOCATION.require(props);
            UUID token = LIVE_SESSION.get();
            if (in == null || token == null || !token.equals(in.getSessionId())) {
                throw bad("LIVE_LOCATION_USE_SESSION_API", "Start a live location from the share-location screen.", "chat.live.use_api");
            }
            return in;                                                          // built by the service: carries no coordinates
        }
        if (type != MessageType.LOCATION || in == null) return in;
        if (in.isLive()) {
            if (props.getFlags().isLiveLocation()) {
                throw bad("LIVE_LOCATION_USE_SESSION_API", "Start a live location from the share-location screen.", "chat.live.use_api");
            }
            return in;                                                          // live location switched off: the old cosmetic flag, untouched
        }
        if (!props.getFlags().isStaticLocation()) return in;                    // switched off: legacy behaviour
        return LocationPayloads.prepareStatic(in, props.getLocation());
    }

    // ── delete / forward ────────────────────────────────────────────────────

    /** Delete-for-everyone / admin delete: the stored files go after the safety delay; a live share ends. */
    public void onMessageDeleted(long messageId) {
        try {
            attachments.deleteForMessage(messageId);
            live.endByMessage(messageId);
        } catch (RuntimeException e) {
            log.warn("[CHAT-ATT] cleanup after delete of {} failed: {}", messageId, e.toString());
        }
    }

    /** A live location can never be forwarded (§6.5): it can only be re-shared by the person themselves. */
    public void assertForwardable(MessageByIdEntity src) {
        if (src.getMedia() != null && src.getMedia().stream().anyMatch(m -> Boolean.TRUE.equals(m.getViewOnce()))) {
            throw bad("VIEW_ONCE_NOT_FORWARDABLE", "A view-once message can't be forwarded.", "chat.view_once.not_forwardable");
        }
        if (MessageType.LIVE_LOCATION.name().equals(src.getType())
                || (MessageType.LOCATION.name().equals(src.getType()) && src.getLocation() != null && src.getLocation().contains("\"live\":true"))) {
            throw bad("LIVE_LOCATION_NOT_FORWARDABLE", "A live location can't be forwarded.", "chat.live.not_forwardable");
        }
    }

    /** Forward by reference: the copy gets its own attachment row so it outlives the original message. */
    public void onForward(MessageByIdEntity src, long newMessageId, UUID forwarderId, UUID targetConversationId, int targetDisappearingSeconds) {
        if (!props.getFlags().isAttachments() || src.getMedia() == null || src.getMedia().isEmpty()) return;
        List<String> keys = src.getMedia().stream().map(MediaRef::getStorageKey).filter(k -> k != null).toList();
        Instant exp = targetDisappearingSeconds > 0 ? Instant.now().plusSeconds(targetDisappearingSeconds) : null;
        java.util.Set<String> done = new java.util.HashSet<>();
        for (ChatAttachment a : store.findByKeys(keys)) {
            if (a.state() != AttachmentState.READY || !done.add(a.storageKey())) continue;   // one reference row per object
            try {
                store.insertReference(a, UUID.randomUUID(), forwarderId, targetConversationId, newMessageId, exp);
            } catch (RuntimeException e) {
                log.warn("[CHAT-ATT] could not record forwarded reference: {}", e.toString());
            }
        }
    }

    private static BadRequestException bad(String code, String msg, String i18nKey) {
        return new BadRequestException(msg, code, Map.of("i18nKey", i18nKey));
    }
}

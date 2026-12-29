package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.DeclareRequest;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.DeclareResponse;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.SignedUrl;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.dto.IngestResult;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.media.service.MediaSignedUrlService;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The chat attachment API's brain (spec §2.2–§2.5, §4): declare → upload (existing resumable chunks) → complete →
 * PROCESSING → READY, plus authorised signed URLs, deletion and the checks a message send needs.
 *
 * <p>It layers ON the existing upload sessions and media ingest (image pipeline, 30 MiB video rule, signature
 * inspection); it does not replace them. Everything it refuses carries a stable {@code errorCode} and an
 * {@code i18nKey} in {@code details} so clients localize it.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatAttachmentService {

    private static final String BASE = "/api/v1/chat";

    private final ChatMediaProperties props;
    private final ChatAttachmentStore store;
    private final ChatMembershipGuard guard;
    private final UploadSessionService uploads;
    private final MediaIngestService mediaIngest;
    private final ChatAttachmentProcessor processor;
    private final ChatAttachmentEvents events;
    private final S3StorageService storage;
    private final MediaSignedUrlService signer;
    private final RateLimiter rateLimiter;
    private final MeterRegistry meters;

    // ── declare ─────────────────────────────────────────────────────────────

    public DeclareResponse declare(UUID userId, DeclareRequest req) {
        ChatFeature.ATTACHMENTS.require(props);
        AttachmentKind kind = AttachmentKind.parse(req.kind());
        if (kind == null) throw bad("CHAT_ATTACHMENT_KIND_INVALID", "Unknown attachment kind.", "chat.upload.kind_invalid");
        if (kind == AttachmentKind.VOICE) ChatFeature.VOICE.require(props);

        ChatMediaProperties.Attachments a = props.getAttachments();
        rateLimiter.check("chat-upload", userId, a.getUploadsPerMinutePerUser(), Duration.ofMinutes(1));
        rateLimiter.check("chat-upload-chat", req.conversationId(), a.getUploadsPerMinutePerChat(), Duration.ofMinutes(1));

        guard.requireSender(req.conversationId(), userId);                  // membership + permission + block (neutral 403)

        FileNameSanitizer.Result name = FileNameSanitizer.sanitize(req.fileName(), props.getLimits().getFileNameMaxChars());
        if (ChatFileTypePolicy.BLOCKED_EXTENSIONS.contains(name.extension())) {
            throw bad(ChatFileTypePolicy.BLOCKED_TYPE, "This file type can't be sent.", "chat.upload.type_blocked");
        }
        long max = maxBytes(kind);
        if (req.sizeBytes() > max) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("maxBytes", max);
            d.put("receivedBytes", req.sizeBytes());
            d.put("i18nKey", "chat.upload.too_large");
            throw new AppException("This file is too large. The maximum size is " + (max / (1024 * 1024)) + " MB.",
                    HttpStatus.PAYLOAD_TOO_LARGE, "CHAT_FILE_TOO_LARGE", d);
        }
        if (kind == AttachmentKind.VOICE && req.durationMs() != null
                && req.durationMs() > props.getLimits().getVoiceMaxSeconds() * 1000L + 1000L) {
            throw bad("VOICE_TOO_LONG", "The recording is longer than " + (props.getLimits().getVoiceMaxSeconds() / 60) + " minutes.", "chat.voice.too_long");
        }
        long quota = props.getLimits().getDailyQuotaBytes();
        if (quota > 0) {
            Instant startOfDay = LocalDate.now(ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
            if (store.bytesSince(userId, startOfDay) + req.sizeBytes() > quota) {
                throw new AppException("Your daily upload limit has been reached.", HttpStatus.PAYLOAD_TOO_LARGE, "CHAT_QUOTA_EXCEEDED",
                        Map.of("i18nKey", "chat.upload.quota", "quotaBytes", quota));
            }
        }

        UploadSessionService.InitResult s = uploads.init(userId, kind.surface().name(), name.displayName(), req.mime(), req.sizeBytes());
        UUID id = UUID.randomUUID();
        store.insertDeclared(id, userId, req.conversationId(), kind, name.displayName(), req.mime(), req.sizeBytes(), s.id(), kind.downloadOnly());
        meters.counter("chat.attachment", "state", "UPLOADING", "kind", kind.name()).increment();
        return new DeclareResponse(id, s.id(), s.chunkBytes(), s.totalChunks(), s.expiresAt(), name.displayName(),
                "/api/v1/uploads/sessions/" + s.id() + "/chunks/{index}", BASE + "/uploads/" + id + "/complete");
    }

    // ── complete / retry / cancel / read ─────────────────────────────────────

    public AttachmentView complete(UUID userId, UUID id) {
        ChatAttachment a = owned(userId, id);
        if (a.state() == AttachmentState.PROCESSING || a.state() == AttachmentState.READY) return AttachmentView.of(a);   // idempotent
        if (a.state() != AttachmentState.UPLOADING) throw conflict(a);

        IngestResult r;
        try {
            r = uploads.complete(userId, a.uploadSessionId());
        } catch (AppException rejected) {
            // A policy rejection of these bytes (type, size, signature): they would be rejected again.
            if (rejected.getStatus().is4xxClientError()) {
                store.markBlocked(id, rejected.getErrorCode() == null ? "UPLOAD_REJECTED" : rejected.getErrorCode(), null);
                store.find(id).ifPresent(events::updated);
            }
            throw rejected;
        }
        String thumbKey = keyFromUrl(r.thumbnailUrl());
        Integer durationMs = r.durationSeconds() == null ? null : r.durationSeconds() * 1000;
        if (!store.markProcessing(id, r.storageKey(), r.assetId(), r.bytes() == null ? a.declaredSizeBytes() : r.bytes(), r.mime(),
                thumbKey, r.width(), r.height(), durationMs)) {
            return AttachmentView.of(store.find(id).orElse(a));
        }
        processor.processAsync(id);
        return AttachmentView.of(store.find(id).orElse(a));
    }

    /** FAILED → PROCESSING again, when the stored object is still there. */
    public AttachmentView retry(UUID userId, UUID id) {
        ChatAttachment a = owned(userId, id);
        if (a.state() != AttachmentState.FAILED) throw conflict(a);
        if (a.storageKey() == null) throw bad("CHAT_ATTACHMENT_NOT_RETRYABLE", "Upload this file again.", "chat.upload.reupload");
        if (!store.markProcessing(id, a.storageKey(), a.assetId(), a.sizeBytes() == null ? a.declaredSizeBytes() : a.sizeBytes(),
                a.mimeType(), a.thumbnailKey(), a.width(), a.height(), a.durationMs())) {
            return AttachmentView.of(store.find(id).orElse(a));
        }
        processor.processAsync(id);
        return AttachmentView.of(store.find(id).orElse(a));
    }

    public void cancel(UUID userId, UUID id) {
        ChatAttachment a = owned(userId, id);
        if (a.state() == AttachmentState.UPLOADING && a.uploadSessionId() != null) uploads.cancel(userId, a.uploadSessionId());
        if (a.messageId() != null) throw conflict(a);                         // already sent: use delete-for-everyone
        delete(a, 0);
    }

    /** The sender sees their own upload in any state; anyone else only a READY attachment of a conversation they are in. */
    public AttachmentView get(UUID userId, UUID id) {
        ChatAttachment a = store.find(id).orElseThrow(() -> notFound(id));
        if (a.isOwnedBy(userId)) return AttachmentView.of(a);
        if (a.state().visibleToReceivers() && guard.canView(a.conversationId(), userId)) return AttachmentView.of(a);
        throw notFound(id);                                                   // never reveal that it exists
    }

    // ── signed URLs ─────────────────────────────────────────────────────────

    public SignedUrl url(UUID userId, UUID id) {
        ChatFeature.ATTACHMENTS.require(props);
        ChatAttachment a = store.find(id).orElseThrow(() -> notFound(id));
        return sign(userId, a);
    }

    /** Message media refs carry a storage key, not an attachment id: resolve it inside the conversation. */
    public SignedUrl urlByKey(UUID userId, UUID conversationId, String key) {
        ChatFeature.ATTACHMENTS.require(props);
        ChatAttachment a = store.findByKey(conversationId, key).orElseThrow(() -> notFound(null));
        return sign(userId, a);
    }

    private SignedUrl sign(UUID userId, ChatAttachment a) {
        boolean uploader = a.isOwnedBy(userId);
        // Current membership decides — a member who was removed loses old files too. Unknown / not allowed → 404.
        if (!guard.canView(a.conversationId(), userId)) throw notFound(a.id());
        if (a.viewOnce()) {
            // BF1: a view-once file has exactly one address, handed out once per recipient by the open endpoint.
            throw new AppException("Open this view-once message from the chat.", HttpStatus.CONFLICT, "VIEW_ONCE_USE_OPEN",
                    Map.of("i18nKey", "chat.view_once.use_open", "attachmentId", a.id()));
        }
        if (a.state() == AttachmentState.DELETED) {
            throw new AppException("This file was deleted.", HttpStatus.GONE, "CHAT_ATTACHMENT_DELETED", Map.of("i18nKey", "chat.attachment.deleted"));
        }
        if (!a.state().visibleToReceivers() && !(uploader && a.state() == AttachmentState.PROCESSING)) throw notFound(a.id());
        if (a.storageKey() == null) {
            throw new AppException("This file is no longer available.", HttpStatus.GONE, "CHAT_ATTACHMENT_UNAVAILABLE", Map.of("i18nKey", "chat.attachment.unavailable"));
        }
        int ttl = props.getAttachments().getUrlTtlSeconds();
        String url;
        if ("PRESIGNED".equals(props.getAttachments().getUrlMode())) {
            url = storage.getPreSignedUrl(a.storageKey(), Math.max(1, (ttl + 59) / 60));
        } else {
            String base = storage.getPublicUrl(a.storageKey());
            if (a.downloadOnly()) base += (base.contains("?") ? "&" : "?") + "dl=1";
            url = signer.sign(base, a.storageKey(), ttl);                    // pass-through when signing is not live
        }
        return new SignedUrl(url, Instant.now().plusSeconds(ttl), a.downloadOnly(), a.displayName(), a.mimeType());
    }

    // ── what a message send needs ───────────────────────────────────────────

    /**
     * Validates the attachment ids of a send request and returns the rows in request order. The sender must own
     * them, they must belong to this conversation, be READY and not yet attached. Anything else is one neutral
     * 400 — it must not reveal whether another user's id exists.
     */
    public List<ChatAttachment> resolveForSend(UUID senderId, UUID conversationId, List<UUID> ids, String body) {
        if (ids == null || ids.isEmpty()) return List.of();
        ChatMediaProperties.Limits l = props.getLimits();
        if (ids.size() > l.getAttachmentsPerMessage()) {
            throw bad("CHAT_TOO_MANY_ATTACHMENTS", "You can send up to " + l.getAttachmentsPerMessage() + " attachments at once.", "chat.upload.too_many");
        }
        if (body != null && body.codePointCount(0, body.length()) > l.getCaptionMaxChars()) {
            throw bad("CHAT_CAPTION_TOO_LONG", "The caption is too long (max " + l.getCaptionMaxChars() + " characters).", "chat.upload.caption_too_long");
        }
        List<ChatAttachment> rows = store.findAll(ids);
        Map<UUID, ChatAttachment> byId = new LinkedHashMap<>();
        rows.forEach(r -> byId.put(r.id(), r));
        List<ChatAttachment> ordered = new ArrayList<>(ids.size());
        int photos = 0;
        for (UUID id : ids) {
            ChatAttachment a = byId.get(id);
            if (a == null || !a.isOwnedBy(senderId) || !a.conversationId().equals(conversationId)
                    || a.state() != AttachmentState.READY || a.messageId() != null) {
                throw bad("CHAT_ATTACHMENT_NOT_READY", "An attachment is not ready to send.", "chat.upload.not_ready");
            }
            if (a.kind() == AttachmentKind.IMAGE) photos++;
            ordered.add(a);
        }
        if (photos > l.getPhotosPerSend()) {
            throw bad("CHAT_TOO_MANY_PHOTOS", "You can send up to " + l.getPhotosPerSend() + " photos at once.", "chat.upload.too_many_photos");
        }
        return ordered;
    }

    /** After the message row exists. Returns false if another request claimed an attachment first. */
    public boolean linkToMessage(List<ChatAttachment> attachments, long messageId, UUID senderId, UUID conversationId,
                                 int disappearingSeconds) {
        if (attachments == null || attachments.isEmpty()) return true;
        List<UUID> ids = attachments.stream().map(ChatAttachment::id).toList();
        Instant expires = disappearingSeconds > 0 ? Instant.now().plusSeconds(disappearingSeconds) : null;
        return store.linkToMessage(ids, messageId, senderId, conversationId, expires) == ids.size();
    }

    // ── deletion ────────────────────────────────────────────────────────────

    /** Delete-for-everyone and disappearing-message expiry: the object goes after the safety delay (§2.4). */
    public int deleteForMessage(long messageId) {
        int n = store.markDeletedByMessage(messageId, Instant.now().plus(Duration.ofMinutes(props.getAttachments().getPurgeDelayMinutes())));
        if (n > 0) meters.counter("chat.attachment", "state", "DELETED").increment(n);
        return n;
    }

    /** Account deletion (§9.8): the user's files and voice messages go with the account. */
    public int deleteAllForUser(UUID userId) {
        List<ChatAttachment> gone = store.deleteAllByUploader(userId, Instant.now());
        return gone.size();
    }

    private void delete(ChatAttachment a, int delayMinutes) {
        store.markDeleted(a.id(), Instant.now().plus(Duration.ofMinutes(delayMinutes)));
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private ChatAttachment owned(UUID userId, UUID id) {
        ChatAttachment a = store.find(id).orElseThrow(() -> notFound(id));
        if (!a.isOwnedBy(userId)) throw notFound(id);
        return a;
    }

    private long maxBytes(AttachmentKind kind) {
        ChatMediaProperties.Limits l = props.getLimits();
        return switch (kind) {
            case IMAGE -> l.getPhotoMaxBytes();
            case VIDEO -> l.getVideoMaxBytes();
            case VOICE, FILE -> l.getFileMaxBytes();
            case AUDIO_FILE -> l.getAudioFileMaxBytes();
        };
    }

    /** {@code /api/v1/media/{key}} → {@code key}; null when the URL is not a proxy URL. */
    static String keyFromUrl(String url) {
        if (url == null) return null;
        String u = url;
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        String marker = "/api/v1/media/";
        int i = u.indexOf(marker);
        return i < 0 ? null : u.substring(i + marker.length());
    }

    private static ResourceNotFoundException notFound(UUID id) { return new ResourceNotFoundException("Attachment", "id", id); }

    private static BadRequestException bad(String code, String message, String i18nKey) {
        return new BadRequestException(message, code, Map.of("i18nKey", i18nKey));
    }

    private static AppException conflict(ChatAttachment a) {
        return new AppException("This attachment cannot be changed right now.", HttpStatus.CONFLICT, "CHAT_ATTACHMENT_STATE",
                Map.of("state", a.state().name(), "i18nKey", "chat.attachment.state"));
    }
}

package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.media.enums.MediaSurface;

/** What the sender says an attachment is (spec §2.2 / §4.2). The server re-derives and verifies it from the bytes. */
public enum AttachmentKind {
    IMAGE(MessageType.IMAGE, MediaSurface.CHAT_MEDIA),
    VIDEO(MessageType.VIDEO, MediaSurface.CHAT_MEDIA),
    /** A recorded voice message — normalised by the worker step (§3.3). */
    VOICE(MessageType.VOICE, MediaSurface.VOICE),
    /** Music / a recording sent as a file; has a simple player but is not a voice message. */
    AUDIO_FILE(MessageType.AUDIO, MediaSurface.CHAT_MEDIA),
    /** Anything else: documents, archives, text. Download-only. */
    FILE(MessageType.FILE, MediaSurface.DOCUMENT);

    private final MessageType messageType;
    private final MediaSurface surface;

    AttachmentKind(MessageType messageType, MediaSurface surface) {
        this.messageType = messageType;
        this.surface = surface;
    }

    public MessageType messageType() { return messageType; }
    public MediaSurface surface()    { return surface; }

    /** Never rendered inline by a browser: served with {@code Content-Disposition: attachment}. */
    public boolean downloadOnly() { return this == FILE; }

    /** Spec §4.4 rule 1: every non-image file is virus-scanned. */
    public boolean needsMalwareScan() { return this != IMAGE; }

    public static AttachmentKind parse(String v) {
        if (v == null) return null;
        try { return valueOf(v.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { return null; }
    }
}

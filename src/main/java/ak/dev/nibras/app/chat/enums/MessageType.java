package ak.dev.nibras.app.chat.enums;

/**
 * The kind of a message row. {@code SYSTEM} messages are group events
 * (member added, title changed, …) stored inline in the timeline so they
 * paginate normally and need no separate mechanism.
 */
public enum MessageType {
    TEXT,
    IMAGE,
    VIDEO,
    /** In-app recorded voice note (waveform, ms duration). */
    VOICE,
    /** Music / audio file (artist/title live in the file's own metadata). */
    AUDIO,
    /** Animated media (animated image or short soundless video loop). */
    GIF,
    STICKER,
    FILE,
    /** Poll/quiz — the poll payload rides in the message's {@code poll} column. */
    POLL,
    /** Geo point / live location — payload in the {@code location} column. */
    LOCATION,
    /**
     * A live-location share (docs/chat/CHAT_MEDIA_LOCATION.md): the message is the visible handle of a
     * {@code live_location_sessions} row; the latest position lives in Redis, never in the message.
     * A legacy {@code LOCATION} message with {@code location.live=true} is treated the same way.
     */
    LIVE_LOCATION,
    /** Shared contact card — payload in the {@code contact} column. */
    CONTACT,
    /** A shared post / reel / story / profile card, stored by REFERENCE and re-checked per viewer at read time. */
    SHARE,
    /** Telegram-style circular video message (media kind {@code VIDEO_NOTE}). */
    VIDEO_NOTE,
    SYSTEM
}

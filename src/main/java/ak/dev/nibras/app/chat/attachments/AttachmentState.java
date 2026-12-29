package ak.dev.nibras.app.chat.attachments;

import java.util.EnumSet;
import java.util.Set;

/** Spec §2.2. {@link #visibleToReceivers()} is the only thing a non-sender may ever be shown. */
public enum AttachmentState {
    /** Bytes are being sent — sender only, with progress, cancel and retry. */
    UPLOADING,
    /** Safety scan, convert, thumbnail, waveform — sender only ("Sending…"). */
    PROCESSING,
    /** Safe and usable — everyone in the chat. */
    READY,
    /** Upload or processing failed — sender only, with Retry and Delete. */
    FAILED,
    /** Failed a safety rule (virus, forbidden type, policy) — the sender sees "This file can't be sent". */
    BLOCKED,
    /** Removed by the sender, an admin or expiry — placeholder text only. */
    DELETED;

    public boolean visibleToReceivers() { return this == READY; }

    /** The legal moves; anything else is a bug or a replayed message and must be refused. */
    public Set<AttachmentState> next() {
        return switch (this) {
            case UPLOADING  -> EnumSet.of(PROCESSING, FAILED, DELETED);
            case PROCESSING -> EnumSet.of(READY, FAILED, BLOCKED, DELETED);
            case READY      -> EnumSet.of(DELETED, BLOCKED);          // BLOCKED: a later re-scan / report found a problem
            case FAILED     -> EnumSet.of(PROCESSING, DELETED);       // Retry
            case BLOCKED    -> EnumSet.of(DELETED);
            case DELETED    -> EnumSet.noneOf(AttachmentState.class);
        };
    }

    public boolean canMoveTo(AttachmentState to) { return next().contains(to); }
}

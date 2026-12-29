package ak.dev.nibras.app.chat.enums;

/**
 * A conversation is either a 1:1 {@code DIRECT} thread or a many-member
 * {@code GROUP}. Everything about the message log, delivery and requests is
 * identical between the two — only membership, roles and system messages differ.
 */
public enum ConversationType {
    DIRECT,
    GROUP,
    /**
     * BF1: "Saved messages" — a private conversation with yourself (notes, files, forwarded messages). Exactly one per
     * user ({@code direct_key = 'saved:<owner>'}), one member (the owner), never a message request, never indexed for
     * anyone else.
     */
    SAVED
}

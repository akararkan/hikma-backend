package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.location.LiveLocationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * The few account / membership events that must stop live locations and clean up chat files (spec §6.4, §9.8).
 * Other modules (auth, admin, social, group members) call exactly one method here; nothing in this class can
 * throw into their flow — a failure is logged and the periodic sweeper ends the share within one interval anyway.
 */
@Slf4j
@Component
public class ChatMediaLifecycle {

    private final LiveLocationService live;
    private final ChatAttachmentService attachments;
    private final ChatMediaProperties props;

    public ChatMediaLifecycle(@Lazy LiveLocationService live, @Lazy ChatAttachmentService attachments, ChatMediaProperties props) {
        this.live = live; this.attachments = attachments; this.props = props;
    }

    /** Sign-out (this device or all). */
    public void onSignedOut(UUID userId) { safe("signout", () -> live.endAll(userId, "SIGNED_OUT")); }

    /** Account disabled by an admin. */
    public void onAccountDisabled(UUID userId) { safe("disabled", () -> live.endAll(userId, "REVOKED")); }

    /** Account deleted: live shares end and the user's files and voice messages are scheduled for removal. */
    public void onAccountDeleted(UUID userId) {
        safe("deleted-live", () -> live.endAll(userId, "REVOKED"));
        safe("deleted-files", () -> attachments.deleteAllForUser(userId));
    }

    /** Block in either direction. */
    public void onBlocked(UUID a, UUID b) { safe("blocked", () -> live.revokeBlocked(a, b)); }

    /** Left, removed or banned from a conversation. */
    public void onLeftConversation(UUID userId, UUID conversationId) { safe("left", () -> live.revokeInConversation(userId, conversationId)); }

    /** The conversation itself was deleted. */
    public void onConversationDeleted(UUID conversationId) { safe("conv-deleted", () -> live.revokeConversation(conversationId)); }

    /** The user revoked the location permission on the device (the client reports it). */
    public void onPermissionLost(UUID userId) { safe("permission", () -> live.endAll(userId, "PERMISSION_LOST")); }

    private void safe(String what, Runnable r) {
        if (!props.getFlags().isLiveLocation() && !props.getFlags().isAttachments()) return;
        try { r.run(); } catch (RuntimeException e) { log.warn("[CHAT-MEDIA] lifecycle '{}' failed: {}", what, e.toString()); }
    }
}

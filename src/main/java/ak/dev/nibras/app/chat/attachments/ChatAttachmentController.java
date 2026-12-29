package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.DeclareRequest;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.DeclareResponse;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.SignedUrl;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Chat uploads and attachments (docs/chat/CHAT_MEDIA_LOCATION.md §API). The bytes travel over the existing
 * resumable {@code /api/v1/uploads/sessions/{id}/chunks/{index}} endpoints; these routes wrap them with the chat
 * life cycle and authorization.
 */
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class ChatAttachmentController {

    private final ChatAttachmentService attachments;
    private final ak.dev.nibras.app.chat.voice.VoiceHeardService voiceHeard;
    private final ViewOnceService viewOnce;

    @PostMapping("/uploads")
    public ResponseEntity<DeclareResponse> declare(@Valid @RequestBody DeclareRequest req, @AuthenticationPrincipal User user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(attachments.declare(requireId(user), req));
    }

    /** Idempotent: a second call while PROCESSING/READY returns the current view. 202 = still processing. */
    @PostMapping("/uploads/{id}/complete")
    public ResponseEntity<AttachmentView> complete(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        AttachmentView v = attachments.complete(requireId(user), id);
        return ResponseEntity.status("READY".equals(v.state()) ? HttpStatus.OK : HttpStatus.ACCEPTED).body(v);
    }

    @PostMapping("/uploads/{id}/retry")
    public ResponseEntity<AttachmentView> retry(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return ResponseEntity.accepted().body(attachments.retry(requireId(user), id));
    }

    @DeleteMapping("/uploads/{id}")
    public ResponseEntity<Void> cancel(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        attachments.cancel(requireId(user), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/attachments/{id}")
    public AttachmentView get(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return attachments.get(requireId(user), id);
    }

    /** A listener played a voice message: tells the sender ("heard") when both receipt settings allow it. Always 204. */
    @PostMapping("/attachments/{id}/heard")
    public ResponseEntity<Void> heard(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        voiceHeard.heard(requireId(user), id);
        return ResponseEntity.noContent().build();
    }

    /** Short-lived, membership-checked download URL (default 10 minutes). */
    @GetMapping("/attachments/{id}/url")
    public SignedUrl url(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return attachments.url(requireId(user), id);
    }

    /**
     * BF1: open a view-once photo / voice message. Once per recipient, while a member, within the open window; answers
     * one short-lived URL. 410 {@code VIEW_ONCE_ALREADY_OPENED} / {@code VIEW_ONCE_EXPIRED}; 403 {@code VIEW_ONCE_SENDER}.
     */
    @PostMapping("/attachments/{id}/view-once/open")
    public ViewOnceService.OpenResult openViewOnce(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return viewOnce.open(requireId(user), id);
    }

    /** Same, for a message media ref that only carries its {@code storageKey}. */
    @GetMapping("/conversations/{conversationId}/attachments/url")
    public SignedUrl urlByKey(@PathVariable UUID conversationId, @RequestParam("key") String key, @AuthenticationPrincipal User user) {
        return attachments.urlByKey(requireId(user), conversationId, key);
    }

    private static UUID requireId(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}

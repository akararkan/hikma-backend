package ak.dev.nibras.app.chat.links;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class LinkPreviewController {

    private final LinkPreviewService service;

    public record Request(@NotNull UUID conversationId, @NotBlank @Size(max = 2048) String url) {}

    /** 200 with the preview, or 204 when there is nothing to show (unsafe URL, previews off, request chat, no metadata). */
    @PostMapping("/link-preview")
    public ResponseEntity<LinkPreview> preview(@Valid @RequestBody Request req, @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return service.preview(user.getId(), req.conversationId(), req.url())
                .map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }
}

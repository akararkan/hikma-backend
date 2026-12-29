package ak.dev.nibras.app.chat.settings;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** {@code /api/v1/chat/settings}: privacy trio + preferences in one document. */
@RestController
@RequestMapping("/api/v1/chat/settings")
@RequiredArgsConstructor
public class ChatSettingsApiController {

    private final ChatPreferencesService service;

    @GetMapping
    public ChatPreferencesService.Settings get(@AuthenticationPrincipal User user) {
        return service.get(requireId(user));
    }

    @PutMapping
    public ChatPreferencesService.Settings put(@RequestBody ChatPreferencesService.Update update, @AuthenticationPrincipal User user) {
        return service.update(requireId(user), update);
    }

    private static java.util.UUID requireId(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}

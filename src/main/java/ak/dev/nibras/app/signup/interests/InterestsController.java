package ak.dev.nibras.app.signup.interests;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Interests API (docs/signup/API.md). Always the caller's own choice: the person comes from the token. */
@RestController
@RequiredArgsConstructor
public class InterestsController {

    private final InterestsService service;

    public record SaveRequest(List<String> more, List<String> less) {}

    @GetMapping("/api/v1/interests/topics")
    public List<InterestsService.Topic> topics() {
        return service.topics();
    }

    @GetMapping("/api/v1/me/interests")
    public InterestsService.Mine mine(@AuthenticationPrincipal User user) {
        return service.mine(me(user));
    }

    @PutMapping("/api/v1/me/interests")
    public InterestsService.Saved save(@RequestBody SaveRequest body, @AuthenticationPrincipal User user) {
        return service.save(me(user), body == null ? null : body.more(), body == null ? null : body.less());
    }

    private static java.util.UUID me(User user) {
        if (user == null) throw new UnauthorizedException("Sign in to choose what you want to see.");
        return user.getId();
    }
}

package ak.dev.nibras.app.signup.onboarding;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.guest.settings.GuestSettingsService;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Where the person is in the steps after sign-up, and the follow list. Always the caller's own data. */
@RestController
@RequiredArgsConstructor
public class OnboardingController {

    private static final Set<String> STEPS = Set.of("interests", "avatar", "contacts", "follow", "notifications", "done");

    private final NamedParameterJdbcTemplate jdbc;
    private final StarterService starter;
    private final GuestSettingsService guestSettings;

    public record StepRequest(String step) {}

    /**
     * {@code step} is the next step to show, or null when the person is done (or signed up before these steps existed).
     * {@code guestNotice.needed} says whether to show the one-time card "People who aren't signed in can now see your public
     * profile and posts" (closed with POST /api/v1/me/guest-notice/ack).
     */
    @GetMapping("/api/v1/me/onboarding")
    public Map<String, Object> get(@AuthenticationPrincipal User user) {
        List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.O1_GET_STEP, Map.of("me", me(user).toString()));
        String step = rows.isEmpty() ? null : (String) rows.get(0).get("onboarding_step");
        Map<String, Object> out = new HashMap<>();
        out.put("step", "done".equals(step) ? null : step);
        out.put("guestNotice", Map.of("needed", guestSettings.noticeNeeded(me(user))));
        return out;
    }

    @PutMapping("/api/v1/me/onboarding")
    public Map<String, Object> put(@RequestBody StepRequest body, @AuthenticationPrincipal User user) {
        if (body == null || body.step() == null || !STEPS.contains(body.step())) {
            throw new AppException("Unknown step.", HttpStatus.BAD_REQUEST, "ONBOARDING_STEP_INVALID");
        }
        jdbc.queryForList(SignupQueries.O2_SET_STEP, Map.of("me", me(user).toString(), "step", body.step()));
        return Map.of("ok", true);
    }

    @GetMapping("/api/v1/me/starter-follows")
    public List<StarterService.Entry> starterFollows(@AuthenticationPrincipal User user) {
        return starter.list(me(user));
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException("Sign in to continue.");
        return user.getId();
    }
}

package ak.dev.nibras.app.suggestions.api;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.suggestions.service.AccountSuggestionService;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Suggested accounts, Popular and Follow back (docs/suggestions/BRIEF.md §7). New paths only: the older
 * /api/v1/posts/suggestions/* and /api/v1/users/who-to-follow keep working as they did. Always the CALLER's lists:
 * the viewer comes from the token, never from a parameter.
 */
@RestController
@RequiredArgsConstructor
public class AccountSuggestionController {

    private static final String AUTH = "Sign in to see suggestions.";

    private final AccountSuggestionService service;

    @GetMapping("/api/v1/suggestions/people")
    public SuggestionDtos.Page people(@RequestParam(defaultValue = "20") int limit,
                                      @RequestParam(required = false) String cursor,
                                      @RequestParam(defaultValue = "false") boolean refresh,
                                      @AuthenticationPrincipal User user) {
        return service.people(me(user), limit, cursor, refresh);
    }

    @GetMapping("/api/v1/suggestions/popular")
    public SuggestionDtos.Page popular(@RequestParam(defaultValue = "20") int limit,
                                       @RequestParam(required = false) String cursor,
                                       @AuthenticationPrincipal User user) {
        return service.popular(me(user), limit, cursor);
    }

    @GetMapping("/api/v1/suggestions/follow-back")
    public SuggestionDtos.Page followBack(@RequestParam(defaultValue = "20") int limit,
                                          @RequestParam(required = false) String cursor,
                                          @AuthenticationPrincipal User user) {
        return service.followBack(me(user), limit, cursor);
    }

    /** X (60 days) or "Don't suggest again" ({@code forever: true}). Safe to repeat. */
    @PostMapping("/api/v1/suggestions/{id}/dismiss")
    public ResponseEntity<Void> dismiss(@PathVariable UUID id, @RequestBody(required = false) SuggestionDtos.DismissRequest body,
                                        @AuthenticationPrincipal User user) {
        service.dismiss(me(user), id, body != null && Boolean.TRUE.equals(body.forever()));
        return ResponseEntity.noContent().build();
    }

    /** Undo: the dismissal is removed and the account may be suggested again. */
    @DeleteMapping("/api/v1/suggestions/{id}/dismiss")
    public ResponseEntity<Void> undo(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        service.undoDismiss(me(user), id);
        return ResponseEntity.noContent().build();
    }

    /** "Clear my dismissed suggestions". */
    @DeleteMapping("/api/v1/suggestions/dismissals")
    public Map<String, Integer> clear(@AuthenticationPrincipal User user) {
        return Map.of("cleared", service.clearDismissals(me(user)));
    }

    @GetMapping("/api/v1/me/suggestion-settings")
    public SuggestionDtos.Settings settings(@AuthenticationPrincipal User user) {
        return service.settings(me(user));
    }

    @PatchMapping("/api/v1/me/suggestion-settings")
    public SuggestionDtos.Settings updateSettings(@RequestBody SuggestionDtos.SettingsPatch body,
                                                  @AuthenticationPrincipal User user) {
        return service.updateSettings(me(user), body);
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException(AUTH);
        return user.getId();
    }
}

package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.dto.ApiErrorResponse;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.UserMessages;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Your Activity v2 (docs/activity/ACTIVITY_API.md). Same prefix as {@code UserActivityController}, whose endpoints and
 * shapes are untouched: its {@code GET /stream} is a literal and wins over {@code GET /{category}}, and its
 * {@code DELETE /{activityId}} is one segment where {@code DELETE /{category}/{id}} is two.
 *
 * <p>The owner is the access token's user; no endpoint takes a user id. Every response, errors included, carries
 * {@code Cache-Control: private, no-store} and {@code Vary: Authorization}.</p>
 */
@RestController
@RequestMapping("/api/v1/users/me/activity")
@RequiredArgsConstructor
public class ActivityV2Controller {

    /** Starting points from the brief (section 14): reads 120/min, removals 60/min, events 30/min. */
    static final int READS_PER_MIN = 120, REMOVALS_PER_MIN = 60, EVENTS_PER_MIN = 30;

    private final ActivityQueryService    queries;
    private final ActivityRemovalService  removals;
    private final ActivitySettingsService settings;
    private final ActivityViewRecorder    recorder;
    private final RateLimiter             rateLimiter;

    /** Runs before every handler of this controller, so error responses carry the headers too. */
    @ModelAttribute
    public void privateNoStore(HttpServletResponse response) {
        ActivityHttp.applyNoStore(response);
    }

    @GetMapping("/summary")
    public ActivityDtos.Summary summary(@AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-read", me, READS_PER_MIN, Duration.ofMinutes(1));
        return queries.summary(me);
    }

    @GetMapping("/settings")
    public ActivityDtos.Settings getSettings(@AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-read", me, READS_PER_MIN, Duration.ofMinutes(1));
        return settings.get(me);
    }

    @PutMapping("/settings")
    public ActivityDtos.Settings putSettings(@RequestBody(required = false) Map<String, Object> body,
                                             @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-remove", me, REMOVALS_PER_MIN, Duration.ofMinutes(1));
        return settings.update(me, body);
    }

    /** 202 whether or not anything was stored (paused, duplicates and unavailable content store nothing). */
    @PostMapping("/events")
    public ResponseEntity<Void> events(@RequestBody(required = false) ActivityDtos.EventBatch body,
                                       @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-events", me, EVENTS_PER_MIN, Duration.ofMinutes(1));
        recorder.recordEvents(me, body == null ? null : body.events());
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    @GetMapping("/{category}")
    public ActivityDtos.Page list(@PathVariable String category,
                                  @RequestParam(required = false) String cursor,
                                  @RequestParam(required = false) Integer limit,
                                  @RequestParam(required = false) String type,
                                  @RequestParam(required = false) String from,
                                  @RequestParam(required = false) String to,
                                  @RequestParam(required = false) String sort,
                                  @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        ActivityCategory c = ActivityCategory.of(category).orElseThrow(ActivityErrors::notFound);
        rateLimiter.check("activity-read", me, READS_PER_MIN, Duration.ofMinutes(1));
        return queries.list(me, c, new ActivityQueryService.ListRequest(cursor, limit, type, from, to, sort));
    }

    @DeleteMapping("/{category}/{id}")
    public ResponseEntity<Void> remove(@PathVariable String category, @PathVariable String id,
                                       @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        ActivityCategory c = ActivityCategory.of(category).orElseThrow(ActivityErrors::notFound);
        rateLimiter.check("activity-remove", me, REMOVALS_PER_MIN, Duration.ofMinutes(1));
        removals.remove(me, c, id);
        return ResponseEntity.noContent().build();
    }

    /** {@code 429 RATE_LIMITED} in the app's error shape, plus the {@code Retry-After} the contract asks for. */
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ApiErrorResponse> rateLimited(RateLimitExceededException ex, HttpServletRequest request) {
        Object ra = ex.getDetails().get("retryAfterSeconds");
        long retryAfter = ra instanceof Number n ? Math.max(1L, n.longValue()) : 60L;
        ApiErrorResponse body = ApiErrorResponse.builder()
                .status(HttpStatus.TOO_MANY_REQUESTS.value())
                .error(HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase())
                .message(ex.getMessage())
                .path(request.getRequestURI())
                .errorCode(ex.getErrorCode())
                .details(ex.getDetails())
                .traceId(ak.dev.nibras.app.common.web.RequestIdFilter.current())
                .build();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(retryAfter))
                .body(body);
    }

    private static UUID owner(User user) {
        if (user == null || user.getId() == null) {
            throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        }
        return user.getId();
    }
}

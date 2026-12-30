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
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.UUID;

/**
 * Your activity, manage tabs (docs/activity-manage/PHASE1_BACKEND.md): what I published, my comments, what I liked, and bulk
 * delete / unlike with Undo.
 *
 * <p>The owner is the access token's user and nothing else: no endpoint declares a user id, and a {@code userId} in a query string
 * or a JSON body is never read. Every response, errors included, carries {@code Cache-Control: private, no-store} and
 * {@code Vary: Authorization}. Reads share the {@code activity-read} bucket (120 a minute); the five bulk calls share one
 * {@code activity-bulk} bucket (10 a minute), whatever they hold up to 100 ids.</p>
 */
@RestController
@RequestMapping("/api/v1/users/me/activity/manage")
@RequiredArgsConstructor
public class ActivityManageController {

    static final int READS_PER_MIN = 120, BULK_PER_MIN = 10;

    private final ManageQueryService queries;
    private final ManageBulkService  bulk;
    private final RateLimiter        rateLimiter;

    /** Runs before every handler of this controller, so error responses carry the headers too. */
    @ModelAttribute
    public void privateNoStore(HttpServletResponse response) {
        ActivityHttp.applyNoStore(response);
    }

    @GetMapping("/summary")
    public ManageDtos.Summary summary(@AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-read", me, READS_PER_MIN, Duration.ofMinutes(1));
        return queries.summary(me);
    }

    @GetMapping("/posts")
    public ManageDtos.Page posts(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                 @RequestParam(required = false) String type, @RequestParam(required = false) String from,
                                 @RequestParam(required = false) String to, @RequestParam(required = false) String sort,
                                 @AuthenticationPrincipal User user) {
        return list(ActivityCategory.MY_POSTS, cursor, limit, type, from, to, sort, user);
    }

    @GetMapping("/comments")
    public ManageDtos.Page comments(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                    @RequestParam(required = false) String type, @RequestParam(required = false) String from,
                                    @RequestParam(required = false) String to, @RequestParam(required = false) String sort,
                                    @AuthenticationPrincipal User user) {
        return list(ActivityCategory.MY_COMMENTS, cursor, limit, type, from, to, sort, user);
    }

    @GetMapping("/likes")
    public ManageDtos.Page likes(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                 @RequestParam(required = false) String type, @RequestParam(required = false) String from,
                                 @RequestParam(required = false) String to, @RequestParam(required = false) String sort,
                                 @AuthenticationPrincipal User user) {
        return list(ActivityCategory.MY_LIKES, cursor, limit, type, from, to, sort, user);
    }

    private ManageDtos.Page list(ActivityCategory tab, String cursor, Integer limit, String type, String from, String to,
                                 String sort, User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-read", me, READS_PER_MIN, Duration.ofMinutes(1));
        return queries.list(me, tab, new ManageQueryService.ListRequest(cursor, limit, type, from, to, sort));
    }

    // ── bulk ─────────────────────────────────────────────────────────────────

    @PostMapping("/posts/delete")
    public ManageDtos.BulkResult deletePosts(@RequestBody(required = false) ManageDtos.IdsRequest body,
                                             @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-bulk", me, BULK_PER_MIN, Duration.ofMinutes(1));
        return bulk.deletePosts(me, body == null ? null : body.ids());
    }

    @PostMapping("/posts/restore")
    public ManageDtos.BulkResult restorePosts(@RequestBody(required = false) ManageDtos.IdsRequest body,
                                              @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-bulk", me, BULK_PER_MIN, Duration.ofMinutes(1));
        return bulk.restorePosts(me, body == null ? null : body.ids());
    }

    @PostMapping("/comments/delete")
    public ManageDtos.BulkResult deleteComments(@RequestBody(required = false) ManageDtos.IdsRequest body,
                                                @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-bulk", me, BULK_PER_MIN, Duration.ofMinutes(1));
        return bulk.deleteComments(me, body == null ? null : body.ids());
    }

    @PostMapping("/likes/remove")
    public ManageDtos.LikeBulkResult removeLikes(@RequestBody(required = false) ManageDtos.LikesRequest body,
                                                 @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-bulk", me, BULK_PER_MIN, Duration.ofMinutes(1));
        return bulk.removeLikes(me, body == null ? null : body.items());
    }

    @PostMapping("/likes/restore")
    public ManageDtos.LikeBulkResult restoreLikes(@RequestBody(required = false) ManageDtos.LikesRequest body,
                                                  @AuthenticationPrincipal User user) {
        UUID me = owner(user);
        rateLimiter.check("activity-bulk", me, BULK_PER_MIN, Duration.ofMinutes(1));
        return bulk.restoreLikes(me, body == null ? null : body.items());
    }

    /** {@code 429 RATE_LIMITED} in the app's error shape, plus {@code Retry-After}. */
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ApiErrorResponse> rateLimited(RateLimitExceededException ex, HttpServletRequest request) {
        return ActivityHttp.rateLimited(ex, request);
    }

    private static UUID owner(User user) {
        if (user == null || user.getId() == null) {
            throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        }
        return user.getId();
    }
}

package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.create.job.PublishJobDtos.*;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.UUID;

/**
 * Publish jobs (docs/create/CREATE_FLOW.md section 2). A user sees and changes only their own jobs: someone else's id is a
 * plain {@code 404 JOB_NOT_FOUND}.
 */
@RestController
@RequestMapping("/api/v1/publish-jobs")
public class PublishJobController {

    private final PublishJobService jobs;
    private final PublishJobEvents events;
    private final JwtTokenProvider jwt;

    public PublishJobController(PublishJobService jobs, PublishJobEvents events, JwtTokenProvider jwt) {
        this.jobs = jobs; this.events = events; this.jwt = jwt;
    }

    private static UUID me() {
        return SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<JobView> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @RequestBody CreateJobRequest body) {
        CreateResult r = jobs.create(me(), key, body);
        return r.created()
                ? ResponseEntity.status(HttpStatus.CREATED).body(r.job())
                : ResponseEntity.ok().header("Idempotent-Replay", "true").body(r.job());
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public JobPage list(@RequestParam(value = "state", required = false) List<String> state,
                        @RequestParam(value = "kind", required = false) String kind,
                        @RequestParam(value = "active", defaultValue = "false") boolean active,
                        @RequestParam(value = "cursor", required = false) String cursor,
                        @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return jobs.list(me(), state, kind, active, cursor, limit);
    }

    @GetMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    public JobView get(@PathVariable UUID id) { return jobs.get(me(), id); }

    @PostMapping("/{id}/start")
    @PreAuthorize("isAuthenticated()")
    public JobView start(@PathVariable UUID id) { return jobs.start(me(), id); }

    @PutMapping("/{id}/items/{position}")
    @PreAuthorize("isAuthenticated()")
    public JobView attach(@PathVariable UUID id, @PathVariable int position, @RequestBody AttachRequest body) {
        return jobs.attach(me(), id, position, body);
    }

    @PostMapping("/{id}/phase")
    @PreAuthorize("isAuthenticated()")
    public JobView phase(@PathVariable UUID id, @RequestBody PhaseRequest body) { return jobs.phase(me(), id, body); }

    @PostMapping("/{id}/pause")
    @PreAuthorize("isAuthenticated()")
    public JobView pause(@PathVariable UUID id, @RequestBody(required = false) PauseRequest body) {
        return jobs.pause(me(), id, body == null ? null : body.reason());
    }

    @PostMapping("/{id}/resume")
    @PreAuthorize("isAuthenticated()")
    public JobView resume(@PathVariable UUID id) { return jobs.resume(me(), id); }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("isAuthenticated()")
    public JobView cancel(@PathVariable UUID id) { return jobs.cancel(me(), id); }

    @PostMapping("/{id}/retry")
    @PreAuthorize("isAuthenticated()")
    public JobView retry(@PathVariable UUID id) { return jobs.retry(me(), id); }

    /**
     * Server-sent events: {@code job} (full job), {@code heartbeat}, {@code end}. Auth: bearer header, or
     * {@code ?token=<access token>} for a browser {@code EventSource}. Ownership is checked on connect (404 otherwise).
     */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("permitAll()")
    public SseEmitter events(@PathVariable UUID id, @RequestParam(value = "token", required = false) String token,
                             HttpServletResponse response) {
        UUID viewer = SecurityUtils.getCurrentUserId().orElse(null);
        if (viewer == null && token != null && !token.isBlank()) {
            try {
                if (jwt.validateToken(token) && "ACCESS".equals(jwt.getTokenType(token))) viewer = jwt.getUserIdFromToken(token);
            } catch (Exception ignored) { /* treated as anonymous below */ }
        }
        if (viewer == null) throw new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED");
        JobView first = jobs.get(viewer, id);               // 404 JOB_NOT_FOUND unless it is the caller's
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        return events.subscribe(id, viewer, first);
    }
}

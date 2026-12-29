package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.moderation.text.service.TextAppealService;
import ak.dev.nibras.app.moderation.text.service.TextModMetrics;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.security.SecurityUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The author's side of text moderation v2 (docs/moderation/DESIGN.md sections 2 and 5), all for signed-in people: the advisory check before posting,
 * their own recent decisions, and appeals. The answers carry no score, no reason, no word, no language and no review state; an escalation is shown
 * as a block and is never appealable.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/moderation")
@PreAuthorize("isAuthenticated()")
public class TextCheckController {

    private final TextModerationService service;
    private final TextAppealService appeals;
    private final RateLimiter limiter;
    private final LocalRateGuard local = new LocalRateGuard();
    private final TextModMetrics metrics;

    public TextCheckController(TextModerationService service, TextAppealService appeals, RateLimiter limiter, TextModMetrics metrics) {
        this.service = service;
        this.appeals = appeals;
        this.limiter = limiter;
        this.metrics = metrics;
    }

    public record CheckRequest(String surface, String text, String parentId, String lang) {
    }

    public record AppealRequest(String decisionId, String note) {
    }

    /**
     * The check before posting: a hint for the nudge, nothing more (the write decides again). 30 a minute and 120 an hour per account, so testing
     * words only fills a counter. A service that is down, slow or not ready, or a surface that is not enforced, answers {@code allow}.
     */
    @PostMapping("/text/check")
    public ResponseEntity<Map<String, Object>> check(@RequestBody(required = false) CheckRequest body) {
        UUID me = SecurityUtils.requireCurrentUserId();
        limiter.check("modtext-check-min", me, 30, Duration.ofMinutes(1));
        limiter.check("modtext-check-hour", me, 120, Duration.ofHours(1));
        local.check("modtext-check-min", me, 30, Duration.ofMinutes(1));          // the same budgets in this process: they still hold when Redis is down
        local.check("modtext-check-hour", me, 120, Duration.ofHours(1));
        TextModerationService.Verdict v;
        try {
            v = service.check(me, body == null ? null : body.surface(), body == null ? null : body.text(), body == null ? null : body.parentId());
        } catch (TextModerationService.InvalidText e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", "INVALID_TEXT");
            err.put("errorCode", "INVALID_TEXT");
            err.put("reason", e.reason());
            err.put("message", "This text can't be checked.");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(CacheControl.noStore()).body(err);
        } catch (RuntimeException e) {
            metrics.count("check.failed_open");                                    // fail open: the write decides again
            log.warn("[MODTEXT] check failed ({}); answering allow", e.getClass().getSimpleName());
            v = new TextModerationService.Verdict("allow", null, null, false, false, false, false, false, "unknown", "unknown", "off", null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("decisionId", v.decisionId() == null ? null : v.decisionId().toString());
        out.put("action", v.wireAction());
        out.put("messageKey", v.messageKey());
        out.put("supportCard", v.supportCard());
        // an escalation answers exactly like a block (the advisory check must not tell a prober which texts are child-safety hits)
        out.put("appealable", v.appealable() || v.escalated());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    /** The last 30 days of this person's decisions that matter to them. No text. */
    @GetMapping("/my-decisions")
    public ResponseEntity<TextAppealService.DecisionPage> myDecisions(@RequestParam(value = "limit", defaultValue = "30") int limit,
                                                                      @RequestParam(value = "cursor", required = false) String cursor) {
        UUID me = SecurityUtils.requireCurrentUserId();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(appeals.myDecisions(me, limit, cursor));
    }

    /** One appeal per decision, a note of at most 500 characters. 404 when the decision is not theirs or cannot be appealed, 409 when one exists. */
    @PostMapping("/appeals")
    public ResponseEntity<Map<String, Object>> appeal(@RequestBody(required = false) AppealRequest body) {
        UUID me = SecurityUtils.requireCurrentUserId();
        limiter.check("modtext-appeal", me, 10, Duration.ofHours(1));
        local.check("modtext-appeal", me, 10, Duration.ofHours(1));
        UUID decision;
        try {
            decision = UUID.fromString(body == null || body.decisionId() == null ? "" : body.decisionId());
        } catch (IllegalArgumentException e) {
            throw ak.dev.nibras.app.moderation.text.service.TextReviewService.notFound();
        }
        long id = appeals.create(me, decision, body.note());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appealId", String.valueOf(id));
        out.put("status", "open");
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(out);
    }

    @GetMapping("/appeals/{id}")
    public ResponseEntity<Map<String, Object>> appealAnswer(@PathVariable("id") String id) {
        UUID me = SecurityUtils.requireCurrentUserId();
        long n;
        try {
            n = Long.parseLong(id);
        } catch (NumberFormatException e) {
            throw ak.dev.nibras.app.moderation.text.service.TextReviewService.notFound();
        }
        TextAppealService.Answer a = appeals.answer(me, n);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appealId", String.valueOf(a.appealId()));
        out.put("status", a.status());
        out.put("answerKey", a.answerKey());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }
}

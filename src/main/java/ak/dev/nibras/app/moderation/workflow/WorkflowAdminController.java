package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.audit.service.AuditLogService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.workflow.WorkflowStore.WRow;
import ak.dev.nibras.app.security.SecurityUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The moderator's side of the workflow (spec: {@code GET /admin/moderation}, {@code POST /admin/moderation/{id}/decision}).
 * Mounted under the existing {@code /api/v1/admin/moderation} prefix on distinct paths — the unified inbox
 * ({@code /queue}, {@code /bulk}), the text review screen ({@code /review}) and the second-opinion admin ({@code /safety})
 * are untouched. {@code {id}} is the MEDIA ASSET id and must be a UUID, so it can never capture those literal paths.
 */
@RestController
@RequestMapping("/api/v1/admin/moderation")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
public class WorkflowAdminController {

    private static final String UUID_SEG = "{id:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}}";

    private final WorkflowStore store;
    private final MediaModerationStore mmStore;
    private final WorkflowDecisionService decisions;
    private final ModerationWorkflowService workflow;
    private final WorkflowProperties props;
    private final MalwareScanService malware;
    private final AuditLogService audit;

    public record DecisionRequest(@NotBlank String action, @NotBlank String reason, @NotNull Integer version) {}

    /** Paginated inbox: open appeals first, then REVIEW, SCAN_FAILED, everything else by recency. */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String status, @RequestParam(required = false) String category,
                                    @RequestParam(required = false) String surface, @RequestParam(required = false) Boolean modelsAgree,
                                    @RequestParam(required = false) String appeal, @RequestParam(required = false) Integer olderThanMinutes,
                                    @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size) {
        int sz = Math.max(1, Math.min(100, size)), pg = Math.max(0, page);
        String st = status == null ? null : status.toUpperCase(Locale.ROOT);
        if (st != null && WorkflowStatus.parse(st) == null) throw new BadRequestException("status must be one of " + java.util.Arrays.toString(WorkflowStatus.values()), "STATUS_INVALID");
        WorkflowStore.ListFilter f = new WorkflowStore.ListFilter(st, category == null ? null : category.toUpperCase(Locale.ROOT), surface, modelsAgree,
                appeal == null ? null : appeal.toUpperCase(Locale.ROOT), olderThanMinutes);
        List<Map<String, Object>> items = new ArrayList<>();
        for (WRow r : store.list(f, sz, pg * sz)) items.add(summary(r));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", store.count(f));
        out.put("page", pg);
        out.put("size", sz);
        return out;
    }

    @GetMapping("/" + UUID_SEG)
    public Map<String, Object> detail(@PathVariable UUID id) {
        WRow r = store.find(id).filter(WRow::workflow).orElseThrow(() -> new ResourceNotFoundException("Media", "id", id));
        Map<String, Object> m = new LinkedHashMap<>(summary(r));
        m.put("fusion", r.fusionResult());
        m.put("coverage", r.coverage());
        m.put("categories", r.categories());
        m.put("decisionReason", r.decisionReason());
        m.put("lastError", r.lastError());
        m.put("appeal", Map.of("status", r.appealStatus(), "text", r.appealText() == null ? "" : r.appealText(),
                "at", r.appealAt() == null ? "" : r.appealAt().toString(), "appealedDecision", r.appealedDecision() == null ? "" : r.appealedDecision()));
        List<Map<String, Object>> scores = new ArrayList<>();
        for (MediaModerationStore.ResultRow s : mmStore.results(id)) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("model", s.modelName());
            o.put("modelVersion", s.modelVersion());
            o.put("policyHash", s.policyHash());
            o.put("category", s.category().name());
            o.put("score", s.score());
            o.put("frameMs", s.frameTMs());
            scores.add(o);
        }
        m.put("scores", scores);
        m.put("jobs", store.jobs(id));
        m.put("timeline", store.timeline(id));
        return m;
    }

    @PostMapping("/" + UUID_SEG + "/decision")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable UUID id, @Valid @RequestBody DecisionRequest req, Authentication auth) {
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
        WorkflowDecisionService.Result r = decisions.decide(id, req.action(), req.reason(), req.version(),
                new WorkflowDecisionService.Actor(SecurityUtils.getCurrentUserId().orElse(null), auth.getName(), admin));
        if (r.changed()) {
            audit.record(SecurityUtils.getCurrentUserId().orElse(null), auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", id,
                    "media decision " + req.action().toUpperCase(Locale.ROOT) + " → " + r.status() + ": " + req.reason());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", r.assetId());
        body.put("status", r.status().name());
        body.put("version", r.version());
        body.put("changed", r.changed());
        body.put("appeal", r.appealStatus());
        return ResponseEntity.ok(body);
    }

    /** Measured false positives, review volume, time to decision. Real numbers only exist after real traffic. */
    @GetMapping("/workflow/stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "30") int days) {
        return store.falsePositiveStats(Math.max(1, Math.min(365, days)));
    }

    @GetMapping("/workflow/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", props.getMode().name());
        m.put("grandfatherBefore", props.getGrandfatherBefore() == null ? null : props.getGrandfatherBefore().toString());
        m.put("malwareScanner", props.getMalware().isEnabled() ? (malware.healthy() ? "up" : "DOWN") : "disabled");
        m.put("outboxBacklog", store.outboxBacklog());
        m.put("outboxOldestDueSeconds", store.oldestDueOutboxSeconds());
        m.put("scanFailed", store.countByStatus("SCAN_FAILED"));
        m.put("inReview", store.countByStatus("REVIEW"));
        return m;
    }

    /** Grandfather legacy assets as APPROVED and enrol orphans. Idempotent; safe to repeat until it reports zero. */
    @PostMapping("/workflow/backfill")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> backfill(@RequestParam(defaultValue = "5000") int limit, Authentication auth) {
        ModerationWorkflowService.BackfillResult r = workflow.backfill(Math.max(1, Math.min(50_000, limit)));
        audit.record(SecurityUtils.getCurrentUserId().orElse(null), auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", null,
                "workflow backfill: grandfathered=%d enrolled=%d".formatted(r.grandfathered(), r.enrolled()));
        return Map.of("grandfathered", r.grandfathered(), "enrolled", r.enrolled());
    }

    private static Map<String, Object> summary(WRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.assetId());
        m.put("ownerId", r.ownerId());
        m.put("surface", r.surface());
        m.put("kind", r.kind());
        m.put("status", r.status().name());
        m.put("version", r.revision());
        m.put("modelsAgree", r.modelsAgree());
        m.put("categories", r.categories());
        m.put("appealStatus", r.appealStatus());
        m.put("attempts", r.attempts());
        m.put("thresholdVersion", r.fusionVersion());
        m.put("reviewer", r.decidedBy());
        m.put("createdAt", r.createdAt() == null ? null : r.createdAt().toString());
        m.put("updatedAt", r.updatedAt() == null ? null : r.updatedAt().toString());
        m.put("decidedAt", r.decidedAt() == null ? null : r.decidedAt().toString());
        return m;
    }
}

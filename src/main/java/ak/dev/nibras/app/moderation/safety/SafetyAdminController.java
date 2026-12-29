package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.audit.service.AuditLogService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Admin surface of the second-opinion layer (spec §9). <b>ADMIN only</b> — per-model scores are never shown to
 * moderators in the normal queue, never to users. Everything here is additive: the existing review queue
 * ({@code /api/v1/admin/moderation/review}) is untouched, and the cases this layer files appear there.
 *
 * <pre>
 * GET  /                      list (state, surface, category, modelsAgree, modelVersion, page, size)
 * GET  /{assetId}             one item: bands, rule fired, agreement, model + policy versions, per-frame scores
 * POST /{assetId}/labels      per-category reviewer verdicts (optimistic lock on revision) → calibration data
 * POST /{assetId}/reevaluate  re-run fusion on STORED scores with the current config — no model call
 * POST /reevaluate            same for a batch (after a threshold change)
 * POST /{assetId}/rescan      queue a fresh scan (report / model upgrade)
 * GET  /stats                 agreement rate, would-hold counts, cleared-by-second-opinion, overturn, latency, queue age
 * GET  /health                ShieldGemma service + breaker + effective mode
 * GET  /config                effective thresholds and switches (no secrets)
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/admin/moderation/safety")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class SafetyAdminController {

    private static final Set<String> VERDICTS = Set.of("CONFIRMED", "FALSE_POSITIVE", "NOT_APPLICABLE");

    private final MediaModerationStore store;
    private final SafetyScanService scans;
    private final SafetyIntake intake;
    private final ShieldGemmaClient sg2;
    private final ShieldGemmaProperties props;
    private final FusionProperties fusionProps;
    private final MediaHoldService holds;
    private final AuditLogService audit;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public record LabelRequest(@NotNull Integer revision, @NotEmpty List<@Valid CategoryLabel> labels) {}
    public record CategoryLabel(@NotNull Category category, @NotNull String verdict) {}

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String state, @RequestParam(required = false) String surface,
                                    @RequestParam(required = false) Category category, @RequestParam(required = false) Boolean modelsAgree,
                                    @RequestParam(required = false) String modelVersion,
                                    @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int s = Math.max(1, Math.min(200, size)), p = Math.max(0, page);
        List<MediaModerationStore.Row> rows = store.list(upper(state), surface, category == null ? null : category.name(),
                modelsAgree, modelVersion, s, p * s);
        List<Map<String, Object>> items = new ArrayList<>();
        for (MediaModerationStore.Row r : rows) items.add(summary(r));
        return Map.of("items", items, "page", p, "size", s);
    }

    @GetMapping("/{assetId}")
    public Map<String, Object> detail(@PathVariable UUID assetId) {
        MediaModerationStore.Row r = store.find(assetId).orElseThrow(() -> new ResourceNotFoundException("No second-opinion record for this asset."));
        Map<String, Object> out = new LinkedHashMap<>(summary(r));
        out.put("executionPlan", json(r.executionPlan()));
        out.put("fusion", json(r.fusionResult()));
        out.put("coverage", json(r.coverage()));
        out.put("reviewLabels", r.reviewLabels());
        out.put("lastError", r.lastError());
        List<Map<String, Object>> scores = new ArrayList<>();
        for (MediaModerationStore.ResultRow x : store.results(assetId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", x.modelName()); m.put("modelVersion", x.modelVersion()); m.put("policyHash", x.policyHash());
            m.put("category", x.category().name()); m.put("score", x.score()); m.put("frameTMs", x.frameTMs());
            m.put("durationMs", x.durationMs());
            scores.add(m);
        }
        out.put("scores", scores);
        out.put("config", fusionProps.toConfig().describe(r.surface()));
        return out;
    }

    @PostMapping("/{assetId}/labels")
    public ResponseEntity<Map<String, Object>> labels(@PathVariable UUID assetId, @Valid @RequestBody LabelRequest req, Authentication auth) {
        MediaModerationStore.Row r = store.find(assetId).orElseThrow(() -> new ResourceNotFoundException("No second-opinion record for this asset."));
        List<String> out = new ArrayList<>();
        for (CategoryLabel l : req.labels()) {
            String v = l.verdict().toUpperCase(java.util.Locale.ROOT);
            if (!VERDICTS.contains(v)) throw new BadRequestException("verdict must be one of " + VERDICTS, "INVALID_LABEL");
            out.add(l.category().name() + ":" + v);
        }
        if (!store.updateLabels(assetId, req.revision(), out)) {
            throw new ConflictException("This record was changed by someone else (revision " + r.revision() + "). Reload and retry.");
        }
        audit.record(null, auth == null ? null : auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", assetId, "review labels: " + out);
        return ResponseEntity.ok(Map.of("assetId", assetId, "reviewLabels", out, "revision", req.revision() + 1));
    }

    @PostMapping("/{assetId}/reevaluate")
    public Map<String, Object> reevaluate(@PathVariable UUID assetId, Authentication auth) {
        SafetyScanService.Reevaluation r;
        try { r = scans.reevaluate(assetId); } catch (IllegalArgumentException e) { throw new ResourceNotFoundException("No second-opinion record for this asset."); }
        audit.record(null, auth == null ? null : auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", assetId,
                "re-evaluated from stored scores → " + r.decision().outcome() + " (" + r.decision().ruleFired() + ")");
        return Map.of("assetId", assetId, "decision", r.decision().toMap(), "applied", r.applied(), "note", r.note() == null ? "" : r.note());
    }

    @PostMapping("/reevaluate")
    public Map<String, Object> reevaluateBatch(@RequestParam(required = false) String state, @RequestParam(defaultValue = "200") int limit, Authentication auth) {
        int n = Math.max(1, Math.min(1000, limit));
        int applied = 0, kept = 0, failed = 0;
        for (MediaModerationStore.Row r : store.list(upper(state), null, null, null, null, n, 0)) {
            try {
                if (scans.reevaluate(r.assetId()).applied()) applied++; else kept++;
            } catch (RuntimeException e) { failed++; }
        }
        audit.record(null, auth == null ? null : auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", null,
                "batch re-evaluation: applied=%d humanKept=%d failed=%d".formatted(applied, kept, failed));
        return Map.of("applied", applied, "humanDecisionKept", kept, "failed", failed);
    }

    @PostMapping("/{assetId}/rescan")
    public ResponseEntity<Map<String, Object>> rescan(@PathVariable UUID assetId, Authentication auth) {
        boolean queued = intake.recheck(assetId, false);
        audit.record(null, auth == null ? null : auth.getName(), AuditOperation.UPDATE, "MEDIA_MODERATION", assetId, "rescan requested (queued=" + queued + ")");
        return ResponseEntity.accepted().body(Map.of("assetId", assetId, "queued", queued));
    }

    @GetMapping("/stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "7") int days) {
        Map<String, Object> out = new HashMap<>(store.stats(Math.max(1, Math.min(365, days))));
        out.put("client", sg2.stats());
        return out;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", props.isEnabled());
        out.put("mode", props.getMode());
        out.put("degradedMode", props.getDegradedMode());
        out.put("active", props.active());
        if (props.isEnabled()) out.put("service", sg2.health());
        out.put("stats", sg2.stats());
        return out;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", props.getMode());
        out.put("requiredSurfaces", props.getRequiredSurfaces());
        out.put("skipSurfaces", props.getSkipSurfaces());
        out.put("shadowSampleRate", props.getShadowSampleRate());
        out.put("monitoringSampleRate", props.getMonitoringSampleRate());
        out.put("video", props.getVideo());
        out.put("fusion", fusionProps.toConfig().describe(null));
        return out;
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private Map<String, Object> summary(MediaModerationStore.Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assetId", r.assetId()); m.put("ownerId", r.ownerId()); m.put("surface", r.surface()); m.put("kind", r.kind());
        m.put("state", r.state()); m.put("mode", r.mode()); m.put("enforcing", r.enforcing()); m.put("reported", r.reported());
        m.put("firstModelScore", r.firstModelScore()); m.put("modelsAgree", r.modelsAgree()); m.put("categories", r.categories());
        m.put("fusionVersion", r.fusionVersion()); m.put("caseId", r.caseId()); m.put("attempts", r.attempts());
        m.put("revision", r.revision()); m.put("createdAt", r.createdAt()); m.put("scannedAt", r.scannedAt()); m.put("decidedBy", r.decidedBy());
        return m;
    }

    private JsonNode json(String s) {
        if (s == null) return null;
        try { return mapper.readTree(s); } catch (Exception e) { return null; }
    }

    private static String upper(String s) { return s == null || s.isBlank() ? null : s.toUpperCase(java.util.Locale.ROOT); }
}

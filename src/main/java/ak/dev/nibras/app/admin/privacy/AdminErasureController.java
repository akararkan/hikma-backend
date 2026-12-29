package ak.dev.nibras.app.admin.privacy;

import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import ak.dev.nibras.app.settings.data.erasure.AccountErasureOrchestrator;
import ak.dev.nibras.app.settings.data.erasure.AccountErasureStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Staff view of account erasures (docs/privacy/ACCOUNT_ERASURE.md). ADMIN only. It reports step STATUS only — never
 * any of the erased data — and "retry" simply re-requests the phase through the orchestrator, whose steps are
 * idempotent by contract. Every retry is written to the admin audit log with its reason.
 */
@RestController
@RequestMapping("/api/v1/admin/privacy/erasure")
@PreAuthorize("hasRole('ADMIN')")
@Validated
public class AdminErasureController {

    private final AccountErasureStore store;
    private final AccountErasureOrchestrator orchestrator;
    private final AdminAuditor auditor;

    public AdminErasureController(AccountErasureStore store, AccountErasureOrchestrator orchestrator, AdminAuditor auditor) {
        this.store = store;
        this.orchestrator = orchestrator;
        this.auditor = auditor;
    }

    public record RetryBody(@NotBlank @Size(max = 500) String reason) { }

    /** Step counts by status, plus the runs that are not finished (failed first). */
    @GetMapping
    public Map<String, Object> overview(@RequestParam(defaultValue = "100") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("counts", store.counts());
        out.put("open", store.openRuns(limit));
        return out;
    }

    /** Every step of one user's erasure (both phases), with attempts and the last error. */
    @GetMapping("/users/{userId}")
    public Map<String, Object> user(@PathVariable UUID userId) {
        auditor.record(AuditOperation.READ, "ACCOUNT_ERASURE", userId, "ADMIN_ERASURE_VIEW");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId);
        out.put("steps", store.rows(userId));
        return out;
    }

    /** Re-runs one phase (DEACTIVATE or ERASE) for a user whose erasure has FAILED or stuck steps. */
    @PostMapping("/users/{userId}/{phase}/retry")
    public Map<String, Object> retry(@PathVariable UUID userId, @PathVariable String phase, @Valid @RequestBody RetryBody body) {
        AccountErasure.Phase p;
        try {
            p = AccountErasure.Phase.valueOf(phase.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new AppException("Unknown phase (use DEACTIVATE or ERASE).", HttpStatus.BAD_REQUEST, "UNKNOWN_PHASE");
        }
        List<AccountErasureStore.Row> rows = store.rows(userId).stream().filter(r -> r.phase() == p).toList();
        if (rows.isEmpty()) {
            throw new AppException("This user has no erasure for that phase.", HttpStatus.NOT_FOUND, "ERASURE_NOT_FOUND");
        }
        if (rows.stream().allMatch(r -> r.status() == AccountErasureStore.Status.DONE)) {
            throw new AppException("Every step of this phase is already done.", HttpStatus.CONFLICT, "ERASURE_ALREADY_DONE");
        }
        orchestrator.request(userId, Set.of(p), "ADMIN_RETRY");
        auditor.record(AuditOperation.UPDATE, "ACCOUNT_ERASURE", userId, "ADMIN_ERASURE_RETRY_" + p.name(), body.reason());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId);
        out.put("phase", p.name());
        out.put("requeued", true);
        return out;
    }
}

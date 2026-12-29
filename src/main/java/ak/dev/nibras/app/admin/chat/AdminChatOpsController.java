package ak.dev.nibras.app.admin.chat;

import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.chat.extras.ChatAdminOpsService;
import ak.dev.nibras.app.chat.extras.ChatMaintenanceJobs;
import ak.dev.nibras.app.chat.extras.ChatSearchReindexJob;
import ak.dev.nibras.app.chat.group.GroupStore;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
import java.util.Map;
import java.util.UUID;

/**
 * BF1: chat operations for staff (docs/chat/CHAT_MEDIA_LOCATION.md §"Admin operations"). ADMIN and MODERATOR, like the
 * rest of {@code /api/v1/admin/chat}; the config view and the re-index job are ADMIN only. Every mutation is written to
 * the audit log through {@link AdminAuditor} with its reason. Nothing here returns file bytes, message text or
 * coordinates.
 */
@RestController
@RequestMapping("/api/v1/admin/chat")
@PreAuthorize("hasRole('ADMIN')")
@Validated
@RequiredArgsConstructor
public class AdminChatOpsController {

    private final ChatAdminOpsService ops;
    private final ChatSearchReindexJob reindex;
    private final ChatMaintenanceJobs jobs;
    private final AdminAuditor auditor;

    public record ReasonBody(@NotBlank @Size(max = 500) String reason) {}

    // ── live location ───────────────────────────────────────────────────────

    @GetMapping("/live-locations/stats")
    public Map<String, Object> liveStats() {
        return ops.liveStats();
    }

    @PostMapping("/live-locations/users/{userId}/stop")
    public Map<String, Object> stopLiveForUser(@PathVariable UUID userId, @jakarta.validation.Valid @RequestBody ReasonBody body) {
        int n = ops.stopLiveForUser(userId);
        auditor.record(AuditOperation.UPDATE, "CHAT_LIVE_LOCATION", userId, "ADMIN_CHAT_LIVE_STOP_USER",
                "ended " + n + " — " + body.reason());
        return Map.of("ended", n);
    }

    @PostMapping("/live-locations/conversations/{conversationId}/stop")
    public Map<String, Object> stopLiveForConversation(@PathVariable UUID conversationId, @jakarta.validation.Valid @RequestBody ReasonBody body) {
        int n = ops.stopLiveForConversation(conversationId);
        auditor.record(AuditOperation.UPDATE, "CHAT_CONVERSATION", conversationId, "ADMIN_CHAT_LIVE_STOP_CONVERSATION",
                "ended " + n + " — " + body.reason());
        return Map.of("ended", n);
    }

    // ── files ───────────────────────────────────────────────────────────────

    @GetMapping("/attachments/{id}")
    public Map<String, Object> attachment(@PathVariable UUID id) {
        return ops.attachment(id);
    }

    /** Removes a chat file for everyone (DELETED placeholder; object purged within about a minute). Reason required. */
    @PostMapping("/attachments/{id}/take-down")
    public Map<String, Object> takeDown(@PathVariable UUID id, @jakarta.validation.Valid @RequestBody ReasonBody body, @AuthenticationPrincipal User admin) {
        boolean changed = ops.takeDown(id, admin == null ? null : admin.getId(), body.reason());
        auditor.record(AuditOperation.DELETE, "CHAT_ATTACHMENT", id, "ADMIN_CHAT_FILE_TAKEDOWN",
                (changed ? "" : "(already deleted) ") + body.reason());
        return Map.of("attachmentId", id, "takenDown", changed);
    }

    // ── groups ──────────────────────────────────────────────────────────────

    /** The group's admin log (90 days, no message content), newest first; page with {@code before} = last id seen. */
    @GetMapping("/groups/{conversationId}/audit")
    public List<GroupStore.AuditRow> groupAudit(@PathVariable UUID conversationId,
                                                @RequestParam(required = false) Long before,
                                                @RequestParam(defaultValue = "50") int limit) {
        auditor.record(AuditOperation.READ, "CHAT_CONVERSATION", conversationId, "ADMIN_CHAT_GROUP_AUDIT_VIEW");
        return ops.groupAudit(conversationId, before, limit);
    }

    // ── config ──────────────────────────────────────────────────────────────

    @GetMapping("/config")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> config() {
        return ops.config();
    }

    // ── search re-index ─────────────────────────────────────────────────────

    public record ReindexBody(Integer perSecond) {}

    @PostMapping("/search/reindex")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ChatMaintenanceJobs.Job> startReindex(@RequestBody(required = false) ReindexBody body,
                                                               @AuthenticationPrincipal User admin) {
        ChatMaintenanceJobs.Job job = reindex.start(admin == null ? null : admin.getId(), body == null ? null : body.perSecond())
                .orElseThrow(() -> new AppException("A re-index is already running or paused.", HttpStatus.CONFLICT, "JOB_ALREADY_RUNNING"));
        auditor.record(AuditOperation.CREATE, "CHAT_MAINTENANCE_JOB", job.id(), "ADMIN_CHAT_SEARCH_REINDEX_START",
                "perSecond=" + job.perSecond());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(job);
    }

    @GetMapping("/search/reindex")
    @PreAuthorize("hasRole('ADMIN')")
    public List<ChatMaintenanceJobs.Job> reindexJobs() {
        return jobs.recent(ChatMaintenanceJobs.SEARCH_REINDEX, 20);
    }

    /** {@code action}: pause | resume | cancel | rate (with {@code perSecond}). */
    @PostMapping("/search/reindex/{jobId}/{action}")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> controlReindex(@PathVariable UUID jobId, @PathVariable String action,
                                              @RequestBody(required = false) ReindexBody body) {
        jobs.find(jobId).orElseThrow(() -> new ResourceNotFoundException("Job", "id", jobId));
        boolean ok = switch (action) {
            case "pause" -> jobs.setStatus(jobId, "RUNNING", "PAUSED");
            case "resume" -> jobs.setStatus(jobId, "PAUSED", "RUNNING");
            case "cancel" -> jobs.finish(jobId, "CANCELLED");
            case "rate" -> body != null && body.perSecond() != null && body.perSecond() > 0
                    && jobs.setRate(jobId, Math.min(body.perSecond(), 5000));
            default -> throw new AppException("Unknown action (use pause, resume, cancel or rate).", HttpStatus.BAD_REQUEST, "UNKNOWN_ACTION");
        };
        auditor.record(AuditOperation.UPDATE, "CHAT_MAINTENANCE_JOB", jobId, "ADMIN_CHAT_SEARCH_REINDEX_" + action.toUpperCase(),
                ok ? null : "no change");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", ok);
        out.put("job", jobs.find(jobId).orElse(null));
        return out;
    }
}

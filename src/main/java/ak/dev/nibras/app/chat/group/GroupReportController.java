package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.entity.ReportEvidence;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.repository.ReportEvidenceRepository;
import ak.dev.nibras.app.settings.safety.service.ReportService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.chat.util.ChatBuckets;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reporting from inside a chat: a message, a member, or the whole group (spec §7.5, §9.4). All three go through the
 * existing report service and admin queue — there is no second review system.
 *
 * <p>Reporting a message can ALSO capture a few messages around it, but only when the reporter explicitly agrees
 * ({@code includeContext}): the client must show them what will be shared, because it is other people's private
 * conversation. Without consent only the single reported message is captured, exactly as before.</p>
 */
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class GroupReportController {

    private static final int CONTEXT_EACH_SIDE = 3;

    private final ReportService reportService;
    private final ReportEvidenceRepository evidenceRepository;
    private final MessageByIdRepository messageById;
    private final MessageByConversationRepository messageByConversation;
    private final ConversationMemberRepository memberRepo;

    public record ReportBody(@NotNull ReportReason reason, String details, boolean includeContext) {}

    @PostMapping("/messages/{messageId}/report")
    @Transactional
    public ResponseEntity<Map<String, Object>> reportMessage(@PathVariable long messageId, @RequestBody ReportBody body,
                                                             @AuthenticationPrincipal User user) {
        UUID me = me(user);
        MessageByIdEntity m = messageById.findById(messageId).orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        requireReadable(m.getConversationId(), me);
        Report report = reportService.submit(me, ReportTargetType.MESSAGE, null, Long.toString(messageId), body.reason(), body.details());
        boolean context = false;
        if (body.includeContext()) context = attachContext(report, m);
        return ResponseEntity.ok(Map.of("reportId", report.getId(), "contextShared", context));
    }

    @PostMapping("/conversations/{id}/report")
    public ResponseEntity<Map<String, Object>> reportGroup(@PathVariable UUID id, @RequestBody ReportBody body,
                                                           @AuthenticationPrincipal User user) {
        UUID me = me(user);
        requireReadable(id, me);
        Report report = reportService.submit(me, ReportTargetType.GROUP, id, body.reason(), body.details());
        return ResponseEntity.ok(Map.of("reportId", report.getId()));
    }

    @PostMapping("/conversations/{id}/members/{userId}/report")
    public ResponseEntity<Map<String, Object>> reportMember(@PathVariable UUID id, @PathVariable UUID userId,
                                                            @RequestBody ReportBody body, @AuthenticationPrincipal User user) {
        UUID me = me(user);
        requireReadable(id, me);
        requireReadable(id, userId);   // only people in the same chat can be reported from it
        Report report = reportService.submit(me, ReportTargetType.USER, userId, body.reason(), body.details());
        return ResponseEntity.ok(Map.of("reportId", report.getId()));
    }

    /** A few messages either side of the reported one — text only, no media, capped — as separate evidence. */
    private boolean attachContext(Report report, MessageByIdEntity m) {
        try {
            int bucket = ChatBuckets.bucketOf(m.getMessageId());
            List<MessageByConversationEntity> around = new ArrayList<>();
            around.addAll(messageByConversation.pageBefore(m.getConversationId(), bucket, m.getMessageId(), CONTEXT_EACH_SIDE));
            around.addAll(messageByConversation.pageAfter(m.getConversationId(), bucket, m.getMessageId(), CONTEXT_EACH_SIDE));
            around.sort(Comparator.comparingLong(MessageByConversationEntity::getMessageId));
            StringBuilder text = new StringBuilder();
            for (MessageByConversationEntity x : around) {
                if (Boolean.TRUE.equals(x.getDeleted()) || x.getBody() == null) continue;
                text.append('[').append(x.getSenderId()).append("] ").append(x.getBody().strip()).append('\n');
            }
            if (text.isEmpty()) return false;
            evidenceRepository.save(ReportEvidence.builder()
                    .reportId(report.getId())
                    .groupKey("ctx:" + report.getGroupKey())
                    .targetType("MESSAGE_CONTEXT")
                    .targetRef(Long.toString(m.getMessageId()))
                    .authorId(m.getSenderId())
                    .contentText(text.length() > 4000 ? text.substring(0, 4000) : text.toString())
                    .entityState("shared with the reporter's consent")
                    .build());
            return true;
        } catch (Exception e) {
            return false;   // context is a courtesy to the reviewer, never a reason to fail the report
        }
    }

    private void requireReadable(UUID cid, UUID userId) {
        ConversationMember mem = memberRepo.findMember(cid, userId).filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", "NOT_A_MEMBER"));
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException("Authentication required");
        return user.getId();
    }
}

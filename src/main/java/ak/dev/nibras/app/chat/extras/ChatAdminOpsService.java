package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.attachments.AttachmentView;
import ak.dev.nibras.app.chat.attachments.ChatAttachment;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentLane;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentStore;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.group.GroupProperties;
import ak.dev.nibras.app.chat.group.GroupStore;
import ak.dev.nibras.app.chat.location.LiveLocationService;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BF1: the chat operations the admin panel needs and the API did not have (docs/chat/CHAT_MEDIA_LOCATION.md §"Admin
 * operations"). The controller audits every mutation; nothing here ever returns file bytes, coordinates or message text.
 */
@Slf4j
@Service
public class ChatAdminOpsService {

    private final LiveLocationService live;
    private final ChatAttachmentStore attachments;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final GroupStore groupStore;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatMediaProperties mediaProps;
    private final GroupProperties groupProps;
    private final ChatExtrasProperties extras;
    private final ChatAttachmentLane lane;
    private final NamedParameterJdbcTemplate jdbc;

    public ChatAdminOpsService(@Lazy LiveLocationService live, ChatAttachmentStore attachments, ConversationRepository conversations,
                               ConversationMemberRepository members, GroupStore groupStore, ChatRealtimeBroadcaster broadcaster,
                               ChatMediaProperties mediaProps, GroupProperties groupProps, ChatExtrasProperties extras,
                               @Lazy ChatAttachmentLane lane, NamedParameterJdbcTemplate jdbc) {
        this.live = live; this.attachments = attachments; this.conversations = conversations; this.members = members;
        this.groupStore = groupStore; this.broadcaster = broadcaster; this.mediaProps = mediaProps;
        this.groupProps = groupProps; this.extras = extras; this.lane = lane; this.jdbc = jdbc;
    }

    // ── live location ───────────────────────────────────────────────────────

    /** Ends every live share of a user (reason REVOKED). Returns how many ended. */
    public int stopLiveForUser(UUID userId) { return live.endAll(userId, "REVOKED"); }

    /** Ends every live share in a conversation (reason REVOKED). */
    public int stopLiveForConversation(UUID conversationId) {
        requireConversation(conversationId);
        return live.revokeConversation(conversationId);
    }

    /** Counts only — never who, where or which chat. */
    public Map<String, Object> liveStats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeSessions", count("SELECT count(*) FROM chat_live_location_sessions WHERE ended_at IS NULL"));
        out.put("activeUsers", count("SELECT count(DISTINCT user_id) FROM chat_live_location_sessions WHERE ended_at IS NULL"));
        out.put("endedLast24h", count("SELECT count(*) FROM chat_live_location_sessions WHERE ended_at > now() - interval '24 hours'"));
        return out;
    }

    // ── files ───────────────────────────────────────────────────────────────

    /** Metadata only (state, kind, size, scan result) — the admin never receives the file through this API. */
    public Map<String, Object> attachment(UUID id) {
        ChatAttachment a = attachments.find(id).orElseThrow(() -> new ResourceNotFoundException("Attachment", "id", id));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attachment", AttachmentView.of(a));
        out.put("uploaderId", a.uploaderId());
        out.put("messageId", a.messageId());
        out.put("scanResult", a.scanResult());
        out.put("viewOnce", a.viewOnce());
        out.put("deletedAt", a.deletedAt());
        return out;
    }

    /**
     * Takes a chat file down: DELETED now (members see "File deleted"), the stored object is purged on the next sweep
     * (within about a minute), and the conversation is told so open clients drop the bubble's media.
     */
    public boolean takeDown(UUID id, UUID adminId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BadRequestException("A reason is required.", "REASON_REQUIRED");
        }
        ChatAttachment a = attachments.find(id).orElseThrow(() -> new ResourceNotFoundException("Attachment", "id", id));
        boolean changed = attachments.takeDown(id, adminId, reason.strip());
        if (changed) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("attachmentId", a.id());
                p.put("messageId", a.messageId());
                broadcaster.broadcast(members.findReadableMemberIds(a.conversationId()), ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.ATTACHMENT_TAKEN_DOWN).conversationId(a.conversationId())
                        .messageId(a.messageId()).payload(p).build());
            } catch (RuntimeException e) {
                log.debug("[CHAT-ADMIN] take-down event failed: {}", e.toString());
            }
        }
        return changed;
    }

    // ── groups ──────────────────────────────────────────────────────────────

    /** The group's own admin log (90 days; never message content), newest first, paged by {@code beforeId}. */
    public List<GroupStore.AuditRow> groupAudit(UUID conversationId, Long beforeId, int limit) {
        requireConversation(conversationId);
        int n = Math.max(1, Math.min(limit, 200));
        return groupStore.auditPage(conversationId, beforeId, n, LocalDateTime.now().minusDays(groupProps.getAuditRetentionDays()));
    }

    // ── config ──────────────────────────────────────────────────────────────

    /** Every chat feature switch and limit in effect (read-only; change them through configuration). */
    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("media", mediaProps);
        out.put("groups", groupProps);
        out.put("extras", extras);
        Map<String, Object> laneInfo = new LinkedHashMap<>();
        laneInfo.put("enabled", extras.getWorkerLane().isEnabled());
        laneInfo.put("queue", ChatAttachmentLane.QUEUE);
        laneInfo.put("dlq", ChatAttachmentLane.DLQ);
        try { laneInfo.put("workerId", lane.workerId()); } catch (RuntimeException ignored) { /* lane not built */ }
        out.put("workerLane", laneInfo);
        return out;
    }

    private void requireConversation(UUID id) {
        if (conversations.findById(id).isEmpty()) throw new ResourceNotFoundException("Conversation", "id", id);
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }
}

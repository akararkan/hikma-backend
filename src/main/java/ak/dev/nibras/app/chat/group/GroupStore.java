package ak.dev.nibras.app.chat.group;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain-SQL access for the group-governance tables of migration 018 (bans, join requests, invitations, audit) and the
 * counters that must NOT be written by whole-entity updates (mention badges). Kept off the entity model on purpose:
 * {@code ConversationMember} is updated as a whole row in many places, and a stale copy would overwrite a badge.
 */
@Repository
@RequiredArgsConstructor
public class GroupStore {

    private final NamedParameterJdbcTemplate jdbc;

    private static Timestamp ts(LocalDateTime t) { return t == null ? null : Timestamp.valueOf(t); }
    private static LocalDateTime ldt(java.sql.Timestamp t) { return t == null ? null : t.toLocalDateTime(); }

    // ── bans ─────────────────────────────────────────────────────────────────

    public void ban(UUID cid, UUID uid, UUID by, String reason) {
        jdbc.update("""
                INSERT INTO chat_group_bans (conversation_id, user_id, banned_by, reason) VALUES (:c,:u,:b,:r)
                ON CONFLICT (conversation_id, user_id) DO UPDATE SET banned_by = EXCLUDED.banned_by, reason = EXCLUDED.reason
                """, new MapSqlParameterSource("c", cid).addValue("u", uid).addValue("b", by).addValue("r", reason));
    }

    public boolean unban(UUID cid, UUID uid) {
        return jdbc.update("DELETE FROM chat_group_bans WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", uid)) > 0;
    }

    public boolean isBanned(UUID cid, UUID uid) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM chat_group_bans WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", uid), Integer.class);
        return n != null && n > 0;
    }

    public List<UUID> bannedAmong(UUID cid, Collection<UUID> users) {
        if (users.isEmpty()) return List.of();
        return jdbc.queryForList("SELECT user_id FROM chat_group_bans WHERE conversation_id=:c AND user_id IN (:u)",
                new MapSqlParameterSource("c", cid).addValue("u", users), UUID.class);
    }

    public record BanRow(UUID userId, UUID bannedBy, String reason, LocalDateTime createdAt) {}

    public List<BanRow> bans(UUID cid) {
        return jdbc.query("SELECT user_id, banned_by, reason, created_at FROM chat_group_bans WHERE conversation_id=:c ORDER BY created_at DESC",
                new MapSqlParameterSource("c", cid),
                (rs, i) -> new BanRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), ldt(rs.getTimestamp(4))));
    }

    // ── join requests ────────────────────────────────────────────────────────

    /** @return true when a NEW pending request was created (false = one is already pending). */
    public boolean openJoinRequest(UUID cid, UUID uid, UUID inviteId) {
        return jdbc.update("""
                INSERT INTO chat_group_join_requests (conversation_id, user_id, status, invite_id) VALUES (:c,:u,'PENDING',:i)
                ON CONFLICT (conversation_id, user_id) DO UPDATE
                   SET status='PENDING', invite_id=EXCLUDED.invite_id, created_at=now(), decided_by=NULL, decided_at=NULL
                 WHERE chat_group_join_requests.status <> 'PENDING'
                """, new MapSqlParameterSource("c", cid).addValue("u", uid).addValue("i", inviteId)) > 0;
    }

    public record JoinRequestRow(UUID userId, UUID inviteId, LocalDateTime createdAt) {}

    public List<JoinRequestRow> pendingRequests(UUID cid, int limit) {
        return jdbc.query("""
                SELECT user_id, invite_id, created_at FROM chat_group_join_requests
                 WHERE conversation_id=:c AND status='PENDING' ORDER BY created_at LIMIT :l
                """, new MapSqlParameterSource("c", cid).addValue("l", limit),
                (rs, i) -> new JoinRequestRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), ldt(rs.getTimestamp(3))));
    }

    public int pendingRequestCount(UUID cid) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM chat_group_join_requests WHERE conversation_id=:c AND status='PENDING'",
                new MapSqlParameterSource("c", cid), Integer.class);
        return n == null ? 0 : n;
    }

    public Optional<String> requestStatus(UUID cid, UUID uid) {
        return jdbc.query("SELECT status FROM chat_group_join_requests WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("c", cid).addValue("u", uid), (rs, i) -> rs.getString(1)).stream().findFirst();
    }

    /** Atomically decide a PENDING request. @return true when this call made the decision (false = already decided). */
    public boolean decideRequest(UUID cid, UUID uid, String status, UUID by) {
        return jdbc.update("""
                UPDATE chat_group_join_requests SET status=:s, decided_by=:b, decided_at=now()
                 WHERE conversation_id=:c AND user_id=:u AND status='PENDING'
                """, new MapSqlParameterSource("s", status).addValue("b", by).addValue("c", cid).addValue("u", uid)) > 0;
    }

    // ── invitations ──────────────────────────────────────────────────────────

    public record InvitationRow(UUID conversationId, UUID inviteeId, UUID inviterId, String kind, String status,
                                LocalDateTime createdAt, LocalDateTime expiresAt) {}

    private static InvitationRow invitation(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new InvitationRow(rs.getObject("conversation_id", UUID.class), rs.getObject("invitee_id", UUID.class),
                rs.getObject("inviter_id", UUID.class), rs.getString("kind"), rs.getString("status"),
                ldt(rs.getTimestamp("created_at")), ldt(rs.getTimestamp("expires_at")));
    }

    /** @return true when a fresh invitation was written; false when a still-valid pending one already exists. */
    public boolean openInvitation(UUID cid, UUID invitee, UUID inviter, String kind, LocalDateTime expiresAt) {
        return jdbc.update("""
                INSERT INTO chat_group_invitations (conversation_id, invitee_id, inviter_id, kind, status, expires_at)
                VALUES (:c,:i,:r,:k,'PENDING',:e)
                ON CONFLICT (conversation_id, invitee_id) DO UPDATE
                   SET inviter_id=EXCLUDED.inviter_id, kind=EXCLUDED.kind, status='PENDING', created_at=now(), expires_at=EXCLUDED.expires_at
                 WHERE chat_group_invitations.status <> 'PENDING' OR chat_group_invitations.expires_at < now()
                """, new MapSqlParameterSource("c", cid).addValue("i", invitee).addValue("r", inviter)
                .addValue("k", kind).addValue("e", ts(expiresAt))) > 0;
    }

    public Optional<InvitationRow> invitationOf(UUID cid, UUID invitee) {
        return jdbc.query("SELECT * FROM chat_group_invitations WHERE conversation_id=:c AND invitee_id=:i",
                new MapSqlParameterSource("c", cid).addValue("i", invitee), (rs, n) -> invitation(rs)).stream().findFirst();
    }

    public boolean hasPendingInvitation(UUID cid, UUID invitee) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM chat_group_invitations
                 WHERE conversation_id=:c AND invitee_id=:i AND status='PENDING' AND expires_at > now()
                """, new MapSqlParameterSource("c", cid).addValue("i", invitee), Integer.class);
        return n != null && n > 0;
    }

    public List<InvitationRow> pendingInvitationsFor(UUID invitee) {
        return jdbc.query("""
                SELECT * FROM chat_group_invitations WHERE invitee_id=:i AND status='PENDING' AND expires_at > now()
                 ORDER BY created_at DESC
                """, new MapSqlParameterSource("i", invitee), (rs, n) -> invitation(rs));
    }

    /** Atomically accept/decline a still-valid PENDING invitation. @return true when this call decided it. */
    public boolean decideInvitation(UUID cid, UUID invitee, String status) {
        return jdbc.update("""
                UPDATE chat_group_invitations SET status=:s
                 WHERE conversation_id=:c AND invitee_id=:i AND status='PENDING' AND expires_at > now()
                """, new MapSqlParameterSource("s", status).addValue("c", cid).addValue("i", invitee)) > 0;
    }

    public int expireInvitations() {
        return jdbc.update("UPDATE chat_group_invitations SET status='EXPIRED' WHERE status='PENDING' AND expires_at <= now()",
                new MapSqlParameterSource());
    }

    // ── audit ────────────────────────────────────────────────────────────────

    public void audit(UUID cid, UUID actor, String action, UUID target, String detailsJson) {
        jdbc.update("""
                INSERT INTO chat_group_audit (conversation_id, actor_id, action, target_id, details)
                VALUES (:c,:a,:x,:t, CAST(:d AS jsonb))
                """, new MapSqlParameterSource("c", cid).addValue("a", actor).addValue("x", action)
                .addValue("t", target).addValue("d", detailsJson));
    }

    public record AuditRow(long id, UUID actorId, String action, UUID targetId, String detailsJson, LocalDateTime createdAt) {}

    public List<AuditRow> auditPage(UUID cid, Long beforeId, int limit, LocalDateTime since) {
        return jdbc.query("""
                SELECT id, actor_id, action, target_id, details::text, created_at FROM chat_group_audit
                 WHERE conversation_id=:c AND created_at >= :since AND (:b::bigint IS NULL OR id < :b)
                 ORDER BY id DESC LIMIT :l
                """, new MapSqlParameterSource("c", cid).addValue("b", beforeId).addValue("l", limit).addValue("since", ts(since)),
                (rs, i) -> new AuditRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getString(5), ldt(rs.getTimestamp(6))));
    }

    public int purgeAudit(LocalDateTime before) {
        return jdbc.update("DELETE FROM chat_group_audit WHERE created_at < :t", new MapSqlParameterSource("t", ts(before)));
    }

    // ── mention badges (never written through the entity) ────────────────────

    /** One statement for the whole mentioned set. {@code first_mention_message_id} keeps the OLDEST unread mention. */
    public void bumpMentions(UUID cid, Collection<UUID> users, long messageId) {
        if (users.isEmpty()) return;
        jdbc.update("""
                UPDATE conversation_members
                   SET mention_count = mention_count + 1,
                       first_mention_message_id = COALESCE(first_mention_message_id, :m)
                 WHERE conversation_id = :c AND user_id IN (:u) AND status IN ('ACTIVE','RESTRICTED')
                """, new MapSqlParameterSource("c", cid).addValue("u", users).addValue("m", messageId));
    }

    /** Reading up to {@code lastRead} clears the badge once the oldest unread mention is covered. */
    public void clearMentionsUpTo(UUID cid, UUID uid, long lastRead) {
        jdbc.update("""
                UPDATE conversation_members SET mention_count = 0, first_mention_message_id = NULL
                 WHERE conversation_id=:c AND user_id=:u AND mention_count > 0
                   AND (first_mention_message_id IS NULL OR first_mention_message_id <= :r)
                """, new MapSqlParameterSource("c", cid).addValue("u", uid).addValue("r", lastRead));
    }

    public record Counters(int unread, int mentions, Long firstMentionMessageId, long lastReadMessageId, long firstUnreadAfter) {}

    public Optional<Counters> counters(UUID cid, UUID uid) {
        return jdbc.query("""
                SELECT unread_count, mention_count, first_mention_message_id, last_read_message_id FROM conversation_members
                 WHERE conversation_id=:c AND user_id=:u
                """, new MapSqlParameterSource("c", cid).addValue("u", uid), (rs, i) -> {
            long first = rs.getLong(3); Long fm = rs.wasNull() ? null : first;
            long lr = rs.getLong(4);
            return new Counters(rs.getInt(1), rs.getInt(2), fm, lr, lr);
        }).stream().findFirst();
    }

    public void setMentionsOnly(UUID cid, UUID uid, boolean on) {
        jdbc.update("UPDATE conversation_members SET mentions_only=:o WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("o", on).addValue("c", cid).addValue("u", uid));
    }

    /** Members who muted everything except mentions — they get bells only for mentions. */
    public List<UUID> mentionsOnlyMembers(UUID cid) {
        return jdbc.queryForList("SELECT user_id FROM conversation_members WHERE conversation_id=:c AND mentions_only AND status IN ('ACTIVE','RESTRICTED')",
                new MapSqlParameterSource("c", cid), UUID.class);
    }

    public void markQuietLeft(UUID cid, UUID uid, boolean quiet) {
        jdbc.update("UPDATE conversation_members SET quiet_left=:q WHERE conversation_id=:c AND user_id=:u",
                new MapSqlParameterSource("q", quiet).addValue("c", cid).addValue("u", uid));
    }

    // ── cursors, counts ─────────────────────────────────────────────────────

    public record Cursor(UUID userId, long lastRead, long lastDelivered) {}

    public List<Cursor> cursors(UUID cid) {
        return jdbc.query("""
                SELECT user_id, last_read_message_id, last_delivered_message_id FROM conversation_members
                 WHERE conversation_id=:c AND status IN ('ACTIVE','RESTRICTED')
                """, new MapSqlParameterSource("c", cid), (rs, i) -> new Cursor(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3)));
    }

    public record MemberBrief(UUID userId, String role, String status, LocalDateTime joinedAt) {}

    public List<MemberBrief> memberBriefs(UUID cid) {
        return jdbc.query("SELECT user_id, role, status, joined_at FROM conversation_members WHERE conversation_id=:c",
                new MapSqlParameterSource("c", cid),
                (rs, i) -> new MemberBrief(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), ldt(rs.getTimestamp(4))));
    }

    // ── user prefs ───────────────────────────────────────────────────────────

    /**
     * "Who can add me to groups" — EVERYONE | FRIENDS | NOBODY. The single source of truth is the chat preferences
     * table the chat-settings screen writes ({@code chat_user_preferences}); no row = FRIENDS (the spec default).
     */
    public String whoCanAddMe(UUID userId) {
        return jdbc.query("SELECT who_can_add_me FROM chat_user_preferences WHERE user_id=:u",
                new MapSqlParameterSource("u", userId), (rs, i) -> rs.getString(1)).stream().findFirst().orElse("FRIENDS");
    }

    // ── pins ─────────────────────────────────────────────────────────────────

    public void setPinExpiry(UUID cid, long messageId, LocalDateTime expiresAt) {
        jdbc.update("UPDATE conversation_pins SET expires_at=:e WHERE conversation_id=:c AND message_id=:m",
                new MapSqlParameterSource("e", ts(expiresAt)).addValue("c", cid).addValue("m", messageId));
    }

    public int pinCount(UUID cid) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM conversation_pins WHERE conversation_id=:c AND (expires_at IS NULL OR expires_at > now())",
                new MapSqlParameterSource("c", cid), Integer.class);
        return n == null ? 0 : n;
    }

    public record ExpiredPin(UUID conversationId, long messageId) {}

    public List<ExpiredPin> expiredPins(int limit) {
        return jdbc.query("SELECT conversation_id, message_id FROM conversation_pins WHERE expires_at IS NOT NULL AND expires_at <= now() LIMIT :l",
                new MapSqlParameterSource("l", limit), (rs, i) -> new ExpiredPin(rs.getObject(1, UUID.class), rs.getLong(2)));
    }

    // ── invite links ─────────────────────────────────────────────────────────

    public void setInviteRequiresApproval(UUID inviteId, boolean on) {
        jdbc.update("UPDATE conversation_invites SET requires_approval=:o WHERE id=:i",
                new MapSqlParameterSource("o", on).addValue("i", inviteId));
    }

    public boolean inviteRequiresApproval(UUID inviteId) {
        return jdbc.query("SELECT requires_approval FROM conversation_invites WHERE id=:i",
                new MapSqlParameterSource("i", inviteId), (rs, i) -> rs.getBoolean(1)).stream().findFirst().orElse(false);
    }

    // ── group lifecycle ──────────────────────────────────────────────────────

    /** Active + restricted member count straight from the rows (the cached counter can drift). */
    public int readableMemberCount(UUID cid) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM conversation_members WHERE conversation_id=:c AND status IN ('ACTIVE','RESTRICTED')",
                new MapSqlParameterSource("c", cid), Integer.class);
        return n == null ? 0 : n;
    }

    public int groupsCreatedSince(UUID owner, LocalDateTime since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM conversations WHERE type='GROUP' AND owner_id=:o AND created_at >= :s",
                new MapSqlParameterSource("o", owner).addValue("s", ts(since)), Integer.class);
        return n == null ? 0 : n;
    }
}

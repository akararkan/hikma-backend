package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConversationRepository extends JdbcRepo<Conversation, UUID> {

    /** Race-safe DM lookup — the {@code UNIQUE(direct_key)} constraint is the arbiter. */
    Optional<Conversation> findByDirectKey(String directKey);

    /**
     * Advance the inbox pointer, but only ever forwards. Because message ids are
     * monotonic Snowflakes, {@code last_message_id < :messageId} guarantees a
     * late-arriving concurrent send can't rewind the preview to an older message.
     * Returns rows affected (0 when a newer message already won the race).
     */
    @Modifying
    @Query("""
        UPDATE conversations
           SET last_message_id = :messageId,
               last_message_at = :at,
               last_message_preview = :preview,
               last_message_sender_id = :senderId,
               last_message_deleted = false
         WHERE id = :id
           AND (last_message_id IS NULL OR last_message_id < :messageId)
        """)
    int advanceLastMessage(@Param("id") UUID id,
                           @Param("messageId") long messageId,
                           @Param("at") LocalDateTime at,
                           @Param("preview") String preview,
                           @Param("senderId") UUID senderId);

    /**
     * Delete for everyone of the newest message: the list keeps showing it, as deleted. Guarded like
     * {@link #refreshLastMessagePreview}, so deleting an older message leaves the row alone.
     */
    @Modifying
    @Query("""
        UPDATE conversations
           SET last_message_preview = :preview,
               last_message_deleted = true
         WHERE id = :id AND last_message_id = :messageId
        """)
    int markLastMessageDeleted(@Param("id") UUID id,
                               @Param("messageId") long messageId,
                               @Param("preview") String preview);

    /** A held message took the pointer with no sender (moderation); its release names the sender, only while it is
     *  still the newest message. */
    @Modifying
    @Query("""
        UPDATE conversations
           SET last_message_sender_id = :senderId
         WHERE id = :id AND last_message_id = :messageId
        """)
    int setLastMessageSender(@Param("id") UUID id,
                             @Param("messageId") long messageId,
                             @Param("senderId") UUID senderId);

    /**
     * Swap the inbox preview of a message that already owns the pointer — the
     * automated-moderation release path, where a placeholder was written at hold
     * time and {@link #advanceLastMessage} would refuse to move sideways. The
     * {@code last_message_id = :messageId} guard makes it a no-op once a newer
     * message has taken the pointer.
     */
    @Modifying
    @Query("""
        UPDATE conversations
           SET last_message_preview = :preview
         WHERE id = :id AND last_message_id = :messageId
        """)
    int refreshLastMessagePreview(@Param("id") UUID id,
                                  @Param("messageId") long messageId,
                                  @Param("preview") String preview);

    /**
     * Atomic member-count delta. It runs immediately, so a subsequent read (the
     * response's {@code conversationService.get(...)}) sees the fresh count.
     */
    @Modifying
    @Query("UPDATE conversations SET member_count = member_count + :delta WHERE id = :id")
    void adjustMemberCount(@Param("id") UUID id, @Param("delta") int delta);

    /** Bulk soft-delete — used where the caller also issued a bulk count update in
     *  the same tx, so a full-entity {@code save()} would overwrite it with a stale row. */
    @Modifying
    @Query("UPDATE conversations SET deleted_at = :at WHERE id = :id")
    void softDelete(@Param("id") UUID id, @Param("at") LocalDateTime at);

    // ── Hard-delete purge (ConversationPurgeJob) ─────────────────────────────────

    /**
     * DIRECT conversations that EVERY member has deleted-for-me AND floored at or
     * past the newest message — nobody can see a single row, so the thread is a
     * hard-delete candidate. Phase 1 of the purge job "retires" these by stamping
     * {@code deletedAt}; the {@code EXISTS} guard keeps a memberless orphan row
     * from qualifying vacuously.
     */
    default List<UUID> findFullyDeletedDirectIds(Pageable pageable) {
        return findFullyDeletedDirectIdRows(Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT c.id FROM conversations c
        WHERE c.type = 'DIRECT'
          AND c.deleted_at IS NULL
          AND EXISTS (
              SELECT 1 FROM conversation_members any_m
              WHERE any_m.conversation_id = c.id)
          AND NOT EXISTS (
              SELECT 1 FROM conversation_members m
              WHERE m.conversation_id = c.id
                AND (m.deleted_at IS NULL
                     OR (c.last_message_id IS NOT NULL AND c.last_message_id > m.cleared_before_message_id)))
          AND NOT EXISTS (
              SELECT 1 FROM scheduled_messages s
              WHERE s.conversation_id = c.id
                AND s.status = 'PENDING')
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findFullyDeletedDirectIdRows(@Param("limit") int limit, @Param("offset") long offset);

    /** Retired DMs whose grace has elapsed — the storage-purge slice, oldest first. */
    default List<Conversation> findRetiredDirectsBefore(LocalDateTime cutoff, Pageable pageable) {
        return findRetiredDirectRows(cutoff, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT * FROM conversations
        WHERE type = 'DIRECT'
          AND deleted_at IS NOT NULL AND deleted_at < :cutoff
        ORDER BY deleted_at ASC
        LIMIT :limit OFFSET :offset
        """)
    List<Conversation> findRetiredDirectRows(@Param("cutoff") LocalDateTime cutoff,
                                             @Param("limit") int limit, @Param("offset") long offset);

    /** Owner-deleted GROUPs whose grace has elapsed, oldest first. */
    default List<Conversation> findRetiredRoomsBefore(LocalDateTime cutoff, Pageable pageable) {
        return findRetiredRoomRows(cutoff, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT * FROM conversations
        WHERE type <> 'DIRECT'
          AND deleted_at IS NOT NULL AND deleted_at < :cutoff
        ORDER BY deleted_at ASC
        LIMIT :limit OFFSET :offset
        """)
    List<Conversation> findRetiredRoomRows(@Param("cutoff") LocalDateTime cutoff,
                                           @Param("limit") int limit, @Param("offset") long offset);

    /** Guarded retire (phase-1 stamp): the eligibility was re-checked in this
     *  transaction; the {@code deletedAt IS NULL} guard closes the last window
     *  against a concurrent owner delete taking the same row. */
    @Modifying
    @Query("UPDATE conversations SET deleted_at = :at WHERE id = :id AND deleted_at IS NULL")
    int retire(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /**
     * Un-retire a DM. Two callers: {@code createDirect} reviving a
     * both-sides-deleted thread someone wants to reopen (both floors still hide
     * the old history, so it reopens empty), and the purge job stepping back from
     * a retired DM that turned out to be resurrect-eligible. DIRECT-only by
     * construction — an owner-deleted group must never come back.
     * {@code @Transactional} on the method because createDirect is deliberately
     * non-transactional (race-catch), and a {@code @Modifying} query needs a
     * transaction of its own.
     *
     * <p>The {@code directKey IS NOT NULL} arm is the purge fence: the moment
     * the purge commits to a conversation it nulls the key under a row lock
     * (see {@code ConversationPurgeService.beginPurge}), after which this
     * update matches nothing — a concurrent {@code createDirect} then falls
     * through to a fresh conversation on the freed key instead of reviving a
     * thread whose storage is being irreversibly destroyed.</p>
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("""
        UPDATE conversations SET deleted_at = NULL
        WHERE id = :id
          AND type = 'DIRECT'
          AND deleted_at IS NOT NULL
          AND direct_key IS NOT NULL
        """)
    int reviveRetiredDirect(@Param("id") UUID id);

    /**
     * Pessimistic hold on one row for the purge's final transaction: the child
     * deletes and the row delete must not interleave with a concurrent
     * {@link #reviveRetiredDirect} — the lock makes the revive wait, observe the
     * deletion, update 0 rows, and fall through to a fresh create.
     */
    /** Row lock ({@code FOR UPDATE}) — held until the surrounding transaction ends. */
    @Query("SELECT * FROM conversations WHERE id = :id FOR UPDATE")
    Optional<Conversation> lockById(@Param("id") UUID id);

    // ── Admin directory ───────────────────────────────────────────────────
    // Metadata browse: projections built from these NEVER include
    // last_message_preview (the known metadata→content leak edge).

    default Page<Conversation> adminBrowse(ConversationType type, String q, boolean includeDeleted,
                                           UUID ownerId, Pageable pageable) {
        return Paging.of(pageable,
                adminBrowseRows(type, q, includeDeleted, ownerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> adminBrowseCount(type, q, includeDeleted, ownerId));
    }

    /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
    String ADMIN_BROWSE_WHERE = """
        WHERE (CAST(:type AS text) IS NULL OR c.type = :type)
          AND (CAST(:q AS text) IS NULL OR LOWER(c.title) LIKE LOWER('%' || CAST(:q AS text) || '%'))
          AND (:includeDeleted = TRUE OR c.deleted_at IS NULL)
          AND (CAST(:ownerId AS uuid) IS NULL OR c.owner_id = :ownerId)
        """;

    @Query("SELECT c.* FROM conversations c " + ADMIN_BROWSE_WHERE
            + " ORDER BY c.created_at DESC LIMIT :limit OFFSET :offset")
    List<Conversation> adminBrowseRows(@Param("type") ConversationType type,
                                       @Param("q") String q,
                                       @Param("includeDeleted") boolean includeDeleted,
                                       @Param("ownerId") UUID ownerId,
                                       @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM conversations c " + ADMIN_BROWSE_WHERE)
    long adminBrowseCount(@Param("type") ConversationType type,
                          @Param("q") String q,
                          @Param("includeDeleted") boolean includeDeleted,
                          @Param("ownerId") UUID ownerId);

    /** Live totals for every type in one scan (admin overview tiles). */
    @Query(value = "SELECT type, COUNT(*) FROM conversations WHERE deleted_at IS NULL GROUP BY type",
           rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countLiveGroupedByType();
}

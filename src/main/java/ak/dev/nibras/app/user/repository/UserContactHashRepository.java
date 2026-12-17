package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.domain.Pageable;
import ak.dev.nibras.app.user.entity.UserContactHash;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface UserContactHashRepository extends JdbcRepo<UserContactHash, UUID> {

    /**
     * Users whose registered identity appears in :ownerId's uploaded contacts.
     *
     * <p>Each identity row is gated by the <b>target's own</b> discoverability
     * setting for that channel — an email identity only matches when the target
     * allows {@code byEmail}, a phone identity only when they allow
     * {@code byPhone}. Enforcing it inside the join is what makes the settings
     * screen truthful; a post-filter would still have leaked the count. A user
     * with no settings row falls back to the entity defaults via the
     * {@code d IS NULL} arm. Soft-deleted accounts are excluded so a match count
     * can never confirm a departed account.</p>
     */
    @Query("""
            SELECT DISTINCT ident.owner_id
            FROM user_contact_hashes mine, user_contact_hashes ident
            WHERE mine.owner_id = :ownerId AND mine.kind = 'CONTACT'
              AND ident.hash = mine.hash
              AND ident.owner_id <> :ownerId
              AND EXISTS (SELECT 1 FROM users u
                          WHERE u.id = ident.owner_id AND u.deleted_at IS NULL)
              AND ((ident.kind = 'IDENTITY'
                    AND NOT EXISTS (SELECT 1 FROM user_discoverability d
                                    WHERE d.user_id = ident.owner_id AND d.by_email = FALSE))
                OR (ident.kind = 'IDENTITY_PHONE'
                    AND NOT EXISTS (SELECT 1 FROM user_discoverability d
                                    WHERE d.user_id = ident.owner_id AND d.by_phone = FALSE)))
            """)
        List<UUID> findMatchedUserIds(@Param("ownerId") UUID ownerId);

    /**
     * Users who uploaded one of :ownerId's identity hashes among THEIR contacts
     * (reverse direction). This arm needs no discoverability gate: it asks
     * "who has me saved", and the answer is only ever combined with the forward
     * match, which is already gated.
     */
    @Query("""
            SELECT DISTINCT theirs.owner_id
            FROM user_contact_hashes my_ident, user_contact_hashes theirs
            WHERE my_ident.owner_id = :ownerId
              AND my_ident.kind IN ('IDENTITY', 'IDENTITY_PHONE')
              AND theirs.kind = 'CONTACT'
              AND theirs.hash = my_ident.hash
              AND theirs.owner_id <> :ownerId
              AND EXISTS (SELECT 1 FROM users u
                          WHERE u.id = theirs.owner_id AND u.deleted_at IS NULL)
            """)
        List<UUID> findReverseMatchedUserIds(@Param("ownerId") UUID ownerId);

    /** Identity rows of one kind for a user — the reconcile read. */
    List<UserContactHash> findByOwnerIdAndKind(UUID ownerId, String kind);

    @Modifying
        @Query("DELETE FROM user_contact_hashes WHERE owner_id = :ownerId AND kind = :kind")
        void deleteByOwnerIdAndKind(@Param("ownerId") UUID ownerId, @Param("kind") String kind);

    boolean existsByOwnerIdAndKind(UUID ownerId, String kind);

    long countByOwnerIdAndKind(UUID ownerId, String kind);

    /** Active users still missing their server-side IDENTITY hash (startup backfill). */
    @Query(value = """
            SELECT u.id, u.email FROM users u
            WHERE u.deleted_at IS NULL
              AND u.id NOT IN (SELECT h.owner_id FROM user_contact_hashes h WHERE h.kind = 'IDENTITY')
            """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> findUsersMissingIdentityHash();

    // ── Admin oversight (docs/admin/discovery-pymk-privacy.md §5.2) ───────

    long countByKind(String kind);

    @Query("SELECT COUNT(DISTINCT owner_id) FROM user_contact_hashes WHERE kind = :kind")
        long countDistinctOwnersByKind(@Param("kind") String kind);

    default List<java.util.UUID> findDistinctContactOwners(Pageable pageable) {
            return findDistinctContactOwnerRows(Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("SELECT DISTINCT owner_id FROM user_contact_hashes WHERE kind = 'CONTACT' LIMIT :limit OFFSET :offset")
        List<java.util.UUID> findDistinctContactOwnerRows(@Param("limit") int limit, @Param("offset") long offset);

    /** Owners approaching the 5000-hash cap — harvesting signal. */
    @Query(value = """
            SELECT owner_id, COUNT(*) FROM user_contact_hashes
            WHERE kind = 'CONTACT'
            GROUP BY owner_id HAVING COUNT(*) >= :threshold
            ORDER BY COUNT(*) DESC
            """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> ownersNearCap(@Param("threshold") long threshold);
}

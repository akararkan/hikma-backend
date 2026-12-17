package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserRepository extends JdbcRepo<User, UUID> {

    /**
     * Batched username lookup — single SQL round-trip via {@code WHERE
     * username IN (?)}. Used by mention resolution in post creation so a
     * single post with N @mentions resolves all of them at once instead of
     * issuing N sequential point reads.
     */
    default List<User> findAllByUsernameIn(Collection<String> usernames) {
        return findAllByUsernames(Sql.strings(usernames));
    }

    @Query("SELECT * FROM users WHERE username = ANY(:usernames)")
    List<User> findAllByUsernames(@Param("usernames") String[] usernames);

    /** Finds a non-deleted user by email — use for profile lookups and auth. */
    Optional<User> findByEmailAndDeletedAtIsNull(String email);

    /** Finds a non-deleted user by username — use for profile lookups and auth. */
    Optional<User> findByUsernameAndDeletedAtIsNull(String username);

    /** Live account already holding this verified E.164 — the one-number-one-account guard. */
    @Query("SELECT * FROM users WHERE phone_e164 = :e164 AND deleted_at IS NULL")
    Optional<User> findActiveByPhoneE164(@Param("e164") String e164);

    boolean existsByEmail(String email);

    boolean existsByUsername(String username);

    boolean existsByUsernameAndDeletedAtIsNull(String username);

    /** Cheap "owner is a live account" probe — used by the privacy VisibilityResolver. */
    boolean existsByIdAndDeletedAtIsNull(UUID id);

    default Page<User> searchUsers(String query, Pageable pageable) {
        return Paging.of(pageable,
                searchUsersRows(query, Paging.limit(pageable), Paging.offset(pageable)),
                () -> searchUsersCount(query));
    }

    /** Case-insensitive substring match on first name, last name, username or email. */
    String NAME_MATCH = """
          AND (LOWER(u.fname)    LIKE LOWER('%' || :q || '%')
            OR LOWER(u.lname)    LIKE LOWER('%' || :q || '%')
            OR LOWER(u.username) LIKE LOWER('%' || :q || '%')
            OR LOWER(u.email)    LIKE LOWER('%' || :q || '%'))
        """;

    @Query("SELECT u.* FROM users u WHERE u.deleted_at IS NULL " + NAME_MATCH + " LIMIT :limit OFFSET :offset")
    List<User> searchUsersRows(@Param("q") String query, @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM users u WHERE u.deleted_at IS NULL " + NAME_MATCH)
    long searchUsersCount(@Param("q") String query);

    /** Search restricted to specific roles — powers the contributor picker (E2). Blank q matches all. */
    default Page<User> searchUsersByRoles(String query,
                                          java.util.Collection<ak.dev.nibras.app.user.enums.Role> roles,
                                          Pageable pageable) {
        String[] names = Sql.names(roles);
        return Paging.of(pageable,
                searchUsersByRolesRows(query, names, Paging.limit(pageable), Paging.offset(pageable)),
                () -> searchUsersByRolesCount(query, names));
    }

    @Query("SELECT u.* FROM users u WHERE u.deleted_at IS NULL AND u.role = ANY(:roles) " + NAME_MATCH
            + " LIMIT :limit OFFSET :offset")
    List<User> searchUsersByRolesRows(@Param("q") String query, @Param("roles") String[] roles,
                                      @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM users u WHERE u.deleted_at IS NULL AND u.role = ANY(:roles) " + NAME_MATCH)
    long searchUsersByRolesCount(@Param("q") String query, @Param("roles") String[] roles);

    /**
     * Indexed full-text search across username + fname + lname + bio. Uses
     * the GIN function index installed by the Liquibase changelog {@code db/changelog/changes/003-search-indexes.yaml}.
     */
    @Query(value = """
        SELECT u.id, ts_rank_cd(to_tsvector('simple',
                  coalesce(u.username,'') || ' ' || coalesce(u.fname,'') || ' ' ||
                  coalesce(u.lname,'')    || ' ' || coalesce(p.profile_bio,'')),
                websearch_to_tsquery('simple', :q)) AS score
        FROM users u
        LEFT JOIN user_profiles p ON p.user_id = u.id
        WHERE u.deleted_at IS NULL
          AND to_tsvector('simple',
                  coalesce(u.username,'') || ' ' || coalesce(u.fname,'') || ' ' ||
                  coalesce(u.lname,'')    || ' ' || coalesce(p.profile_bio,''))
              @@ websearch_to_tsquery('simple', :q)
        ORDER BY score DESC, u.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchUsersFts(@Param("q") String q, @Param("limit") int limit);

    /**
     * Trigram fuzzy fallback — typo-tolerant. Uses {@code gin_trgm_ops}
     * indexes so partial / misspelled names still come back fast.
     */
    @Query(value = """
        SELECT u.id, GREATEST(similarity(coalesce(u.username,''), :q),
                              similarity(coalesce(u.fname,''),    :q),
                              similarity(coalesce(u.lname,''),    :q)) AS score
        FROM users u
        WHERE u.deleted_at IS NULL
          AND (coalesce(u.username,'') % :q
            OR coalesce(u.fname,'')    % :q
            OR coalesce(u.lname,'')    % :q)
        ORDER BY score DESC, u.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchUsersTrgm(@Param("q") String q, @Param("limit") int limit);

    /**
     * Mention-picker autocomplete — optimised for keystroke-by-keystroke
     * typing. Prefix matches on username win first (Twitter / Slack style),
     * then prefix matches on first/last name, and finally trigram-similar
     * fallbacks pick up typos. Trigram + LIKE both ride the existing GIN
     * indexes from the Liquibase changelog {@code db/changelog/changes/003-search-indexes.yaml}.
     */
    @Query(value = """
        SELECT u.id,
               CASE WHEN LOWER(u.username) LIKE LOWER(:q || '%') THEN 3.0
                    WHEN LOWER(u.fname)    LIKE LOWER(:q || '%') THEN 2.0
                    WHEN LOWER(u.lname)    LIKE LOWER(:q || '%') THEN 2.0
                    ELSE GREATEST(similarity(coalesce(u.username,''), :q),
                                  similarity(coalesce(u.fname,''),    :q),
                                  similarity(coalesce(u.lname,''),    :q))
               END AS score
        FROM users u
        WHERE u.deleted_at IS NULL
          AND (LOWER(u.username) LIKE LOWER(:q || '%')
            OR LOWER(u.fname)    LIKE LOWER(:q || '%')
            OR LOWER(u.lname)    LIKE LOWER(:q || '%')
            OR coalesce(u.username,'') % :q
            OR coalesce(u.fname,'')    % :q
            OR coalesce(u.lname,'')    % :q)
        ORDER BY score DESC, length(u.username) ASC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findMentionCandidates(@Param("q") String q, @Param("limit") int limit);

    default Page<User> findAllActive(Pageable pageable) {
        return findByDeletedAtIsNull(pageable);
    }

    Page<User> findByDeletedAtIsNull(Pageable pageable);

    /**
     * Keyset-paginated ID-only scan of active, enabled users. Used by
     * fan-out jobs (trending digest, broadcasts) that need to reach every
     * user without materialising full {@code User} rows or paying the
     * offset-paging cost on a multi-million-row table.
     *
     * <p>Pass {@code null} for the first page; pass the last id of the
     * previous page for subsequent pages. Stop when the result is short.</p>
     */
    default List<UUID> findActiveUserIdsAfter(UUID after, Pageable pageable) {
        return findActiveUserIdsAfterRows(after, Paging.limit(pageable), Paging.offset(pageable));
    }

    /** Keyset page over enabled, non-deleted user ids; a NULL {@code after} starts from the beginning. */
    @Query("""
        SELECT id FROM users
        WHERE deleted_at IS NULL
          AND is_enabled = true
          AND (CAST(:after AS uuid) IS NULL OR id > :after)
        ORDER BY id ASC
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findActiveUserIdsAfterRows(@Param("after") UUID after,
                                          @Param("limit") int limit, @Param("offset") long offset);

    default Page<User> findActiveByRoles(Collection<ak.dev.nibras.app.user.enums.Role> roles, Pageable pageable) {
        String[] names = Sql.names(roles);
        return Paging.of(pageable,
                findActiveByRolesRows(names, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countActiveByRoles(names));
    }

    @Query("""
        SELECT * FROM users
        WHERE deleted_at IS NULL
          AND role = ANY(:roles)
        ORDER BY created_at DESC, id ASC
        LIMIT :limit OFFSET :offset
        """)
    List<User> findActiveByRolesRows(@Param("roles") String[] roles,
                                     @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM users WHERE deleted_at IS NULL AND role = ANY(:roles)")
    long countActiveByRoles(@Param("roles") String[] roles);

    @Query("SELECT * FROM users WHERE id = :id AND deleted_at IS NULL")
    Optional<User> findActiveById(@Param("id") UUID id);

    /**
     * Batch resolve a set of usernames to {id, username} tuples.
     * Used by the mention extractor to turn @-handles into recipients in one
     * round trip. Usernames are case-insensitive — extractor lower-cases them
     * before passing in.
     */
    default List<User> findActiveByUsernameIn(Collection<String> usernames) {
        return findActiveByLowerUsernames(Sql.strings(usernames));
    }

    @Query("SELECT * FROM users WHERE deleted_at IS NULL AND LOWER(username) = ANY(:usernames)")
    List<User> findActiveByLowerUsernames(@Param("usernames") String[] usernames);

    /** Batch fetch active users by id — single round trip for the consumer side. */
    default List<User> findActiveByIdIn(Collection<UUID> ids) {
        return findActiveByIds(Sql.uuids(ids));
    }

    @Query("SELECT * FROM users WHERE id = ANY(:ids) AND deleted_at IS NULL")
    List<User> findActiveByIds(@Param("ids") UUID[] ids);

    /**
     * Batch fetch active users <em>with their profile eagerly joined</em> — one
     * round trip that also carries the avatar, so identity enrichment never
     * triggers an N+1 on the LAZY profile.
     */
    /** Same rows as {@link #findActiveByIdIn}: the profile row always comes with a user now. */
    default List<User> findActiveWithProfileByIdIn(Collection<UUID> ids) {
        return findActiveByIds(Sql.uuids(ids));
    }

    /**
     * Slim projection for the email pipeline — just enough fields to decide
     * whether to send and where. Avoids loading the full User entity (with
     * all its {@code @ManyToOne}/{@code @OneToMany} fields and the audit
     * envelope) on every notification.
     */
    @Query("""
        SELECT u.id AS user_id, u.email AS email,
               COALESCE(u.fname, '') || ' ' || COALESCE(u.lname, '') AS full_name,
               u.email_notifications_enabled AS email_notifications_enabled,
               u.email_social_enabled        AS email_social_enabled,
               u.email_mentions_enabled      AS email_mentions_enabled,
               u.email_system_enabled        AS email_system_enabled,
               u.email_trending_enabled      AS email_trending_enabled
        FROM users u
        WHERE u.id = :id AND u.deleted_at IS NULL
        """)
    Optional<ak.dev.nibras.app.email.UserEmailContext> findEmailContextById(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE users SET last_login_at = LOCALTIMESTAMP WHERE id = :id")
    void updateLastLogin(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE users SET deleted_at = LOCALTIMESTAMP, is_enabled = false WHERE id = :id")
    void softDelete(@Param("id") UUID id);

    /**
     * "Who to follow" — verified and popular accounts the viewer has not yet
     * followed and hasn't blocked (or been blocked by). Ordered: account type
     * priority then follower count DESC. Self-excluded. Block-excluded via
     * subquery so we never receive an empty-list bind parameter.
     */
    @Query(value = """
        SELECT u.* FROM users u
        LEFT JOIN user_profiles p ON p.user_id = u.id
        WHERE u.deleted_at IS NULL
          AND u.id != :viewerId
          AND u.id NOT IN (
              SELECT uf.following_id FROM user_follows uf WHERE uf.follower_id = :viewerId
          )
          AND u.id NOT IN (
              SELECT ub.blocked_id  FROM user_blocks ub WHERE ub.blocker_id  = :viewerId
              UNION
              SELECT ub.blocker_id  FROM user_blocks ub WHERE ub.blocked_id  = :viewerId
          )
        ORDER BY
            CASE u.role
                WHEN 'SCHOLAR'    THEN 0
                WHEN 'RESEARCHER' THEN 1
                ELSE 2
            END ASC,
            COALESCE(p.follower_count, 0) DESC,
            u.created_at ASC
        LIMIT :limit
        """)
    List<User> findWhoToFollow(@Param("viewerId") UUID viewerId,
                               @Param("limit")    int limit);

    /** Anonymous variant — no viewer exclusions, just the global ranking. */
    @Query(value = """
        SELECT u.* FROM users u
        LEFT JOIN user_profiles p ON p.user_id = u.id
        WHERE u.deleted_at IS NULL
        ORDER BY
            CASE u.role
                WHEN 'SCHOLAR'    THEN 0
                WHEN 'RESEARCHER' THEN 1
                ELSE 2
            END ASC,
            COALESCE(p.follower_count, 0) DESC,
            u.created_at ASC
        LIMIT :limit
        """)
    List<User> findWhoToFollowAnon(@Param("limit") int limit);

    // ═════════════════════════════════════════════════════════════════════
    //  Admin directory & growth analytics (docs/admin/users-roles.md §3, §6)
    // ═════════════════════════════════════════════════════════════════════

    /**
     * The admin directory query — every filter optional, newest signups
     * first, soft-deleted rows included ({@code deleted} filter selects them
     * explicitly). Avatars are hydrated separately via
     * {@link #findActiveWithProfileByIdIn} (the profile join-fetch gotcha).
     */
    default Page<User> adminDirectory(Role role, Boolean enabled, Boolean deleted, Boolean emailVerified,
                                      java.time.LocalDateTime from, java.time.LocalDateTime to,
                                      Pageable pageable) {
        return Paging.of(pageable,
                adminDirectoryRows(role, enabled, deleted, emailVerified, from, to,
                        Paging.limit(pageable), Paging.offset(pageable)),
                () -> adminDirectoryCount(role, enabled, deleted, emailVerified, from, to));
    }

    /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
    String ADMIN_DIRECTORY_WHERE = """
            WHERE (CAST(:role AS text) IS NULL OR u.role = :role)
              AND (CAST(:enabled AS boolean) IS NULL OR u.is_enabled = :enabled)
              AND (CAST(:deleted AS boolean) IS NULL OR (u.deleted_at IS NOT NULL) = :deleted)
              AND (CAST(:emailVerified AS boolean) IS NULL OR (u.email_verified_at IS NOT NULL) = :emailVerified)
              AND (CAST(:from AS timestamp) IS NULL OR u.created_at >= :from)
              AND (CAST(:to   AS timestamp) IS NULL OR u.created_at <= :to)
            """;

    @Query("SELECT u.* FROM users u " + ADMIN_DIRECTORY_WHERE
            + " ORDER BY u.created_at DESC, u.id ASC LIMIT :limit OFFSET :offset")
    List<User> adminDirectoryRows(@Param("role") Role role,
                                  @Param("enabled") Boolean enabled,
                                  @Param("deleted") Boolean deleted,
                                  @Param("emailVerified") Boolean emailVerified,
                                  @Param("from") java.time.LocalDateTime from,
                                  @Param("to") java.time.LocalDateTime to,
                                  @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM users u " + ADMIN_DIRECTORY_WHERE)
    long adminDirectoryCount(@Param("role") Role role,
                             @Param("enabled") Boolean enabled,
                             @Param("deleted") Boolean deleted,
                             @Param("emailVerified") Boolean emailVerified,
                             @Param("from") java.time.LocalDateTime from,
                             @Param("to") java.time.LocalDateTime to);

    long countByDeletedAtIsNull();

    long countByRoleAndDeletedAtIsNull(Role role);

    @Query("SELECT COUNT(*) FROM users WHERE created_at >= :after AND deleted_at IS NULL")
    long countByCreatedAtGreaterThanEqualAndDeletedAtIsNull(@Param("after") java.time.LocalDateTime after);

    long countByEmailVerifiedAtIsNotNullAndDeletedAtIsNull();

    long countByPhoneVerifiedAtIsNotNullAndDeletedAtIsNull();

    long countByTwoFactorEnabledTrueAndDeletedAtIsNull();

    @Query(value = "SELECT role, COUNT(*) FROM users WHERE deleted_at IS NULL GROUP BY role",
           rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> countGroupedByRole();

    @Query(value = """
            SELECT CAST(date_trunc('day', u.created_at) AS date) AS day, COUNT(*) AS n
            FROM users u
            WHERE u.created_at >= :from
            GROUP BY 1 ORDER BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> signupsPerDay(@Param("from") java.time.LocalDateTime from);

    /** Signup-cohort membership for the retention grid — ids only, index-range scan. */
    default List<UUID> findIdsCreatedBetween(LocalDateTime from, LocalDateTime to, Pageable pageable) {
        return findIdsCreatedBetweenRows(from, to, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT id FROM users
        WHERE created_at >= :from AND created_at < :to AND deleted_at IS NULL
        ORDER BY id ASC
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findIdsCreatedBetweenRows(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM users WHERE created_at >= :from AND created_at < :to")
    long countCreatedBetween(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** Role-only point read — quota/permission checks that must not load the entity. */
    @Query("SELECT role FROM users WHERE id = :id AND deleted_at IS NULL")
    Optional<Role> roleOf(@Param("id") UUID id);
}

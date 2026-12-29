package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.enums.ResearchStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ResearchRepository extends JdbcRepo<Research, UUID> {

    Optional<Research> findBySlugAndDeletedAtIsNull(String slug);

    Optional<Research> findByShareTokenAndDeletedAtIsNull(String shareToken);

    Optional<Research> findByIdAndDeletedAtIsNull(UUID id);

    /** Same row as {@link #findByIdAndDeletedAtIsNull}: the researcher always comes with a research. */
    default Optional<Research> findByIdWithResearcher(UUID id) {
        return findByIdAndDeletedAtIsNull(id);
    }

    // ── Feed queries ─────────────────────────────────────────────────────────

    /**
     * Public research feed. Authors and their profiles are loaded for the
     * whole page in one batch each ({@code ResearchHydrator}), so the card
     * mapper can read {@code researcher.getProfileImage()} freely.
     */
    Page<Research> findByStatusAndDeletedAtIsNullOrderByPublishedAtDesc(ResearchStatus status, Pageable pageable);

    String KEYSET_WHERE = """
        WHERE r.status = 'PUBLISHED'
          AND r.deleted_at IS NULL
          AND r.researcher_id <> ALL(:blocked)
          AND (CAST(:afterTime AS timestamp) IS NULL
               OR (r.published_at, r.id) < (CAST(:afterTime AS timestamp), CAST(:afterId AS uuid)))
        """;

    /** Published papers after a keyset position, newest first (index {@code idx_research_feed_keyset}). */
    @Query("SELECT r.* FROM researches r " + KEYSET_WHERE + " ORDER BY r.published_at DESC, r.id DESC LIMIT :limit")
    List<Research> findPublishedKeyset(@Param("blocked") UUID[] blocked,
                                       @Param("afterTime") LocalDateTime afterTime,
                                       @Param("afterId") UUID afterId,
                                       @Param("limit") int limit);

    /** The same, restricted to papers filed under any of {@code topicIds}. */
    @Query("SELECT r.* FROM researches r " + KEYSET_WHERE + """
          AND EXISTS (SELECT 1 FROM research_topics rt WHERE rt.research_id = r.id AND rt.topic_id = ANY(:topicIds))
        ORDER BY r.published_at DESC, r.id DESC
        LIMIT :limit
        """)
    List<Research> findPublishedInTopicsKeyset(@Param("topicIds") Integer[] topicIds,
                                               @Param("blocked") UUID[] blocked,
                                               @Param("afterTime") LocalDateTime afterTime,
                                               @Param("afterId") UUID afterId,
                                               @Param("limit") int limit);

    /** Block-aware feed: hides researches whose author is in a block edge with the viewer. */
    default Page<Research> findFeedExcluding(ResearchStatus status, List<UUID> blockedIds, Pageable pageable) {
        UUID[] blocked = Sql.uuids(blockedIds);
        return Paging.of(pageable,
                findFeedExcludingRows(status, blocked, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countFeedExcluding(status, blocked));
    }

    @Query("""
        SELECT * FROM researches
        WHERE status = :status
          AND deleted_at IS NULL
          AND researcher_id <> ALL(:blockedIds)
        ORDER BY published_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> findFeedExcludingRows(@Param("status") ResearchStatus status,
                                         @Param("blockedIds") UUID[] blockedIds,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM researches
        WHERE status = :status
          AND deleted_at IS NULL
          AND researcher_id <> ALL(:blockedIds)
        """)
    long countFeedExcluding(@Param("status") ResearchStatus status, @Param("blockedIds") UUID[] blockedIds);

    Page<Research> findByResearcherIdAndDeletedAtIsNull(UUID researcherId, Pageable pageable);

    Page<Research> findByResearcherIdAndStatusAndDeletedAtIsNull(
            UUID researcherId, ResearchStatus status, Pageable pageable);

    /** Profile-stat count: a researcher's PUBLISHED, non-deleted research. */
    long countByResearcherIdAndStatusAndDeletedAtIsNull(UUID researcherId, ResearchStatus status);

    /**
     * Drafts whose scheduled publish time has arrived — driven by the
     * scheduled-publish job. Each row carries its researcher, so the job can
     * read the owner id directly.
     */
    @Query("""
        SELECT * FROM researches
        WHERE status = :status
          AND deleted_at IS NULL
          AND scheduled_publish_at IS NOT NULL
          AND scheduled_publish_at <= :now
        """)
    List<Research> findDueForScheduledPublish(@Param("status") ResearchStatus status,
                                              @Param("now") LocalDateTime now);

    // Following feed: published research from followed researchers.
    // Authors + profiles batch-loaded — same as the public feed above.
    default Page<Research> findFollowingFeed(List<UUID> researcherIds, Pageable pageable) {
        UUID[] ids = Sql.uuids(researcherIds);
        return Paging.of(pageable,
                findFollowingFeedRows(ids, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countFollowingFeed(ids));
    }

    @Query("""
        SELECT * FROM researches
        WHERE researcher_id = ANY(:researcherIds)
          AND status = 'PUBLISHED'
          AND deleted_at IS NULL
        ORDER BY published_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> findFollowingFeedRows(@Param("researcherIds") UUID[] researcherIds,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM researches
        WHERE researcher_id = ANY(:researcherIds)
          AND status = 'PUBLISHED'
          AND deleted_at IS NULL
        """)
    long countFollowingFeed(@Param("researcherIds") UUID[] researcherIds);

    // ── LIKE search ──────────────────────────────────────────────────────────

    default Page<Research> searchPublished(String query, Pageable pageable) {
        return Paging.of(pageable,
                searchPublishedRows(query, Paging.limit(pageable), Paging.offset(pageable)),
                () -> searchPublishedCount(query));
    }

    @Query("""
        SELECT r.*
        FROM researches r
        WHERE r.deleted_at IS NULL
          AND r.status = 'PUBLISHED'
          AND (LOWER(r.title) LIKE LOWER('%' || :q || '%')
               OR LOWER(r.keywords) LIKE LOWER('%' || :q || '%')
               OR LOWER(r.abstract_text) LIKE LOWER('%' || :q || '%'))
        ORDER BY r.published_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> searchPublishedRows(@Param("q") String query,
            @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*)
        FROM researches r
        WHERE r.deleted_at IS NULL
          AND r.status = 'PUBLISHED'
          AND (LOWER(r.title) LIKE LOWER('%' || :q || '%')
               OR LOWER(r.keywords) LIKE LOWER('%' || :q || '%')
               OR LOWER(r.abstract_text) LIKE LOWER('%' || :q || '%'))
        """)
    long searchPublishedCount(@Param("q") String query);

    // ── Full-text search (PostgreSQL GIN index) ───────────────────────────────

    default Page<Research> fullTextSearch(String tsQuery, Pageable pageable) {
        return Paging.of(pageable,
                fullTextSearchRows(tsQuery, Paging.limit(pageable), Paging.offset(pageable)),
                () -> fullTextSearchCount(tsQuery));
    }

    /**
     * Full-text match on title + abstract + description + keywords. The document
     * expression is exactly the one {@code idx_research_fts} is built on, so the
     * GIN index serves it. (The previous version read a {@code search_vector}
     * column that does not exist in this schema.)
     */
    String FTS_DOCUMENT = "to_tsvector('simple', coalesce(r.title, '') || ' ' || coalesce(r.abstract_text, '') || ' ' || coalesce(r.description, '') || ' ' || coalesce(r.keywords, ''))";

    @Query("SELECT r.* FROM researches r WHERE r.deleted_at IS NULL AND r.status = 'PUBLISHED'"
            + " AND " + FTS_DOCUMENT + " @@ to_tsquery('simple', :tsQuery)"
            + " ORDER BY ts_rank(" + FTS_DOCUMENT + ", to_tsquery('simple', :tsQuery)) DESC"
            + " LIMIT :limit OFFSET :offset")
    List<Research> fullTextSearchRows(@Param("tsQuery") String tsQuery,
                                      @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM researches r WHERE r.deleted_at IS NULL AND r.status = 'PUBLISHED'"
            + " AND " + FTS_DOCUMENT + " @@ to_tsquery('simple', :tsQuery)")
    long fullTextSearchCount(@Param("tsQuery") String tsQuery);

    // ── Tag search ───────────────────────────────────────────────────────────

    default Page<Research> findByTags(List<String> tagNames, Pageable pageable) {
        String[] tags = Sql.strings(tagNames);
        return Paging.of(pageable,
                findByTagsRows(tags, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByTags(tags));
    }

    @Query("""
        SELECT r.* FROM researches r
        WHERE r.deleted_at IS NULL
          AND r.status = 'PUBLISHED'
          AND EXISTS (SELECT 1 FROM research_tags t WHERE t.research_id = r.id AND t.tag_name = ANY(:tagNames))
        ORDER BY r.published_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> findByTagsRows(@Param("tagNames") String[] tagNames,
                                  @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM researches r
        WHERE r.deleted_at IS NULL
          AND r.status = 'PUBLISHED'
          AND EXISTS (SELECT 1 FROM research_tags t WHERE t.research_id = r.id AND t.tag_name = ANY(:tagNames))
        """)
    long countByTags(@Param("tagNames") String[] tagNames);

    // ── Counter adjustments ───────────────────────────────────────────────────

    @Modifying
    @Query("UPDATE researches SET view_count = view_count + 1 WHERE id = :id")
    void incrementViewCount(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE researches SET download_count = download_count + 1 WHERE id = :id")
    void incrementDownloadCount(@Param("id") UUID id);

    // Clamp at zero — concurrent decrements (rapid react/un-react, comment
    // race) must never push the counter negative.
    @Modifying
    @Query("UPDATE researches SET reaction_count = GREATEST(reaction_count + :delta, 0) WHERE id = :id")
    void adjustReactionCount(@Param("id") UUID id, @Param("delta") int delta);

    @Modifying
    @Query("UPDATE researches SET comment_count = GREATEST(comment_count + :delta, 0) WHERE id = :id")
    void adjustCommentCount(@Param("id") UUID id, @Param("delta") int delta);

    @Modifying
    @Query("UPDATE researches SET save_count = GREATEST(save_count + :delta, 0) WHERE id = :id")
    void adjustSaveCount(@Param("id") UUID id, @Param("delta") int delta);

    @Modifying
    @Query("UPDATE researches SET share_count = share_count + 1 WHERE id = :id")
    void incrementShareCount(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE researches SET citation_count = citation_count + 1 WHERE id = :id")
    void incrementCitationCount(@Param("id") UUID id);

    boolean existsBySlug(String slug);

    // ═════════════════════════════════════════════════════════════════════
    //  Admin browse (docs/admin/research-qna.md §4) — all statuses,
    //  soft-deleted included when :deleted says so.
    // ═════════════════════════════════════════════════════════════════════

    default Page<Research> adminBrowse(ak.dev.nibras.app.research.enums.ResearchStatus status,
                                       UUID researcherId, String ircId, String q, Pageable pageable) {
        return Paging.of(pageable,
                adminBrowseRows(status, researcherId, ircId, q, Paging.limit(pageable), Paging.offset(pageable)),
                () -> adminBrowseCount(status, researcherId, ircId, q));
    }

    /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
    String ADMIN_BROWSE_WHERE = """
        WHERE (CAST(:status AS text) IS NULL OR r.status = :status)
          AND (CAST(:researcherId AS uuid) IS NULL OR r.researcher_id = :researcherId)
          AND (CAST(:ircId AS text) IS NULL OR r.irc_id = :ircId OR r.legacy_irc_id = :ircId)
          AND (CAST(:q AS text) IS NULL OR LOWER(r.title) LIKE LOWER('%' || CAST(:q AS text) || '%'))
          AND r.deleted_at IS NULL
        """;

    @Query("SELECT r.* FROM researches r " + ADMIN_BROWSE_WHERE
            + " ORDER BY r.created_at DESC LIMIT :limit OFFSET :offset")
    List<Research> adminBrowseRows(@Param("status") ak.dev.nibras.app.research.enums.ResearchStatus status,
                                   @Param("researcherId") UUID researcherId,
                                   @Param("ircId") String ircId,
                                   @Param("q") String q,
                                   @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM researches r " + ADMIN_BROWSE_WHERE)
    long adminBrowseCount(@Param("status") ak.dev.nibras.app.research.enums.ResearchStatus status,
                          @Param("researcherId") UUID researcherId,
                          @Param("ircId") String ircId,
                          @Param("q") String q);

    long countByStatusAndDeletedAtIsNull(ak.dev.nibras.app.research.enums.ResearchStatus status);

    long countByDeletedAtIsNull();

    @Query(value = """
            SELECT CAST(date_trunc('day', r.created_at) AS date), COUNT(*)
            FROM researches r
            WHERE r.created_at >= :from AND r.deleted_at IS NULL
            GROUP BY 1 ORDER BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> createdPerDay(@Param("from") java.time.LocalDateTime from);

    default Page<Research> topByDownloads(Pageable pageable) {
        return Paging.of(pageable,
                topByDownloadsRows(Paging.limit(pageable), Paging.offset(pageable)),
                () -> countPublished());
    }

    @Query("""
        SELECT r.*
        FROM researches r
        WHERE r.status = 'PUBLISHED'
          AND r.deleted_at IS NULL
        ORDER BY r.download_count DESC, r.created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> topByDownloadsRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*)
        FROM researches r
        WHERE r.status = 'PUBLISHED'
          AND r.deleted_at IS NULL
        """)
    long countPublished();

    default Page<Research> topByCitations(Pageable pageable) {
        return Paging.of(pageable,
                topByCitationsRows(Paging.limit(pageable), Paging.offset(pageable)),
                this::countPublished);
    }

    @Query("""
        SELECT r.*
        FROM researches r
        WHERE r.status = 'PUBLISHED'
          AND r.deleted_at IS NULL
        ORDER BY r.citation_count DESC, r.created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Research> topByCitationsRows(@Param("limit") int limit, @Param("offset") long offset);

    // ── scalars that do not need the row ────────────────────────────────────

    /** Next value of the IRC identifier sequence ({@code IRC-YYYY-NNNNNN}). */
    @Query("SELECT nextval('research_irc_seq')")
    long nextIrcSequence();

    /** Author of a research, without loading it (ownership checks). */
    @Query("SELECT researcher_id FROM researches WHERE id = :id")
    UUID findResearcherIdById(@Param("id") UUID id);
}

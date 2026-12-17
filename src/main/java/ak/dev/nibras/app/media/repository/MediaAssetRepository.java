package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.Collection;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaStatus;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface MediaAssetRepository extends JdbcRepo<MediaAsset, UUID> {

    /** Dedup short-circuit (§20.5) — a READY asset with the same content hash. */
    Optional<MediaAsset> findFirstByContentHashAndStatus(String contentHash, MediaStatus status);

    /** Storage usage report (§15): total stored bytes per media type for a user. */
    @Query("""
            SELECT m.type AS type, COALESCE(SUM(m.stored_bytes), 0) AS bytes
            FROM media_assets m
            WHERE m.owner_id = :ownerId
            GROUP BY m.type
            """)
        List<TypeBytes> sumStoredBytesByType(@Param("ownerId") UUID ownerId);

    @Query("SELECT COALESCE(SUM(stored_bytes), 0) FROM media_assets WHERE owner_id = :ownerId")
        long sumStoredBytes(@Param("ownerId") UUID ownerId);

    /** Originals whose 7-day retention has elapsed (§20.6 raw/ cleanup). */
    @Query("SELECT * FROM media_assets WHERE purge_original_at < :cutoff")
        List<MediaAsset> findByPurgeOriginalAtBefore(@Param("cutoff") LocalDateTime cutoff);

    // ── Admin surface (docs/admin/media-storage.md §5) ────────────────────

    /** Status/type/owner-filtered admin browse — every filter optional. */
    default Page<MediaAsset> adminBrowse(MediaStatus status,
                                             ak.dev.nibras.app.media.enums.MediaAssetType type,
                                             UUID ownerId, LocalDateTime from, LocalDateTime to,
                                             Pageable pageable) {
            return Paging.of(pageable,
                    adminBrowseRows(status, type, ownerId, from, to, Paging.limit(pageable), Paging.offset(pageable)),
                    () -> adminBrowseCount(status, type, ownerId, from, to));
        }

        /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
        String ADMIN_BROWSE_WHERE = """
            WHERE (CAST(:status AS text) IS NULL OR m.status = :status)
              AND (CAST(:type AS text) IS NULL OR m.type = :type)
              AND (CAST(:ownerId AS uuid) IS NULL OR m.owner_id = :ownerId)
              AND (CAST(:from AS timestamp) IS NULL OR m.created_at >= :from)
              AND (CAST(:to   AS timestamp) IS NULL OR m.created_at <= :to)
            """;

        @Query("SELECT m.* FROM media_assets m " + ADMIN_BROWSE_WHERE
                + " ORDER BY m.created_at DESC LIMIT :limit OFFSET :offset")
        List<MediaAsset> adminBrowseRows(@Param("status") MediaStatus status,
                                         @Param("type") ak.dev.nibras.app.media.enums.MediaAssetType type,
                                         @Param("ownerId") UUID ownerId,
                                         @Param("from") LocalDateTime from,
                                         @Param("to") LocalDateTime to,
                                         @Param("limit") int limit, @Param("offset") long offset);

        @Query("SELECT COUNT(*) FROM media_assets m " + ADMIN_BROWSE_WHERE)
        long adminBrowseCount(@Param("status") MediaStatus status,
                              @Param("type") ak.dev.nibras.app.media.enums.MediaAssetType type,
                              @Param("ownerId") UUID ownerId,
                              @Param("from") LocalDateTime from,
                              @Param("to") LocalDateTime to);

    default Page<MediaAsset> findByStatusOrderByCreatedAtDesc(MediaStatus status, Pageable pageable) {
            return Paging.of(pageable,
                    findByStatusRows(status, Paging.limit(pageable), Paging.offset(pageable)),
                    () -> countByStatus(status));
        }

        @Query("SELECT * FROM media_assets WHERE status = :status ORDER BY created_at DESC LIMIT :limit OFFSET :offset")
        List<MediaAsset> findByStatusRows(@Param("status") MediaStatus status,
                                          @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM media_assets WHERE status = :status")
        long countByStatus(@Param("status") MediaStatus status);

    @Query(value = "SELECT status, COUNT(*) FROM media_assets GROUP BY status",
               rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> countGroupedByStatus();

    @Query("SELECT COALESCE(SUM(stored_bytes), 0) FROM media_assets")
        long sumStoredBytesPlatform();

    default List<Object[]> topOwnersByStoredBytes(Pageable pageable) {
            return topOwnersByStoredBytesRows(Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query(value = """
            SELECT m.owner_id, CAST(COALESCE(SUM(m.stored_bytes), 0) AS bigint) AS bytes, COUNT(*)
            FROM media_assets m
            GROUP BY m.owner_id
            ORDER BY bytes DESC
            LIMIT :limit OFFSET :offset
            """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> topOwnersByStoredBytesRows(@Param("limit") int limit, @Param("offset") long offset);

    /** Other assets sharing this content hash (dedup-delete hazard guard). */
    @Query("SELECT COUNT(*) FROM media_assets WHERE content_hash = :contentHash AND id <> :id")
        long countByContentHashAndIdNot(@Param("contentHash") String contentHash, @Param("id") UUID id);

    /** Abandoned intents: PENDING rows never completed (raw/ leak L2). */
    @Query("SELECT * FROM media_assets WHERE status = :status AND created_at < :cutoff")
        List<MediaAsset> findByStatusAndCreatedAtBefore(@Param("status") MediaStatus status,
                                                        @Param("cutoff") LocalDateTime cutoff);

    /** Stuck-PROCESSING candidates for the sweeper — stale by last update, oldest first. */
    default List<MediaAsset> findByStatusAndUpdatedAtBefore(MediaStatus status, LocalDateTime cutoff,
                                                                Pageable pageable) {
            return findByStatusAndUpdatedAtBeforeRows(status, cutoff, Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
            SELECT * FROM media_assets
            WHERE status = :status
              AND updated_at < :cutoff
            ORDER BY updated_at ASC
            LIMIT :limit OFFSET :offset
            """)
        List<MediaAsset> findByStatusAndUpdatedAtBeforeRows(@Param("status") MediaStatus status,
                                                            @Param("cutoff") LocalDateTime cutoff,
                                                            @Param("limit") int limit, @Param("offset") long offset);

    /**
     * READY videos old enough for the ladder-original purge: an HLS master
     * exists (adaptive playback keeps working) AND a stored {@code original}
     * rendition remains to reclaim. Dedup reference rows ({@code storedBytes
     * = 0} — their rendition rows point at another asset's objects) are
     * excluded at the query; the job additionally skips assets with dedup
     * siblings. Oldest first, paged by the job.
     */
    default List<MediaAsset> findLadderOriginalPurgeCandidates(
                MediaStatus status,
                java.util.Collection<ak.dev.nibras.app.media.enums.MediaAssetType> types,
                LocalDateTime cutoff,
                Pageable pageable) {
            return findLadderOriginalPurgeCandidateRows(status, Sql.names(types), cutoff,
                    Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
            SELECT m.* FROM media_assets m
            WHERE m.status = :status
              AND m.type = ANY(:types)
              AND m.updated_at < :cutoff
              AND m.stored_bytes > 0
              AND EXISTS (SELECT 1 FROM media_renditions h
                          WHERE h.media_id = m.id AND h.label = 'hls')
              AND EXISTS (SELECT 1 FROM media_renditions o
                          WHERE o.media_id = m.id AND o.label = 'original')
            ORDER BY m.updated_at ASC
            LIMIT :limit OFFSET :offset
            """)
        List<MediaAsset> findLadderOriginalPurgeCandidateRows(@Param("status") MediaStatus status,
                                                              @Param("types") String[] types,
                                                              @Param("cutoff") LocalDateTime cutoff,
                                                              @Param("limit") int limit, @Param("offset") long offset);

    // ── Daily quota enforcement (idx_media_owner (owner_id, created_at)) ──

    @Query("SELECT COUNT(*) FROM media_assets WHERE owner_id = :ownerId AND created_at >= :since")
        long countByOwnerSince(@Param("ownerId") UUID ownerId, @Param("since") LocalDateTime since);

    @Query("""
            SELECT COALESCE(SUM(original_bytes), 0) FROM media_assets
            WHERE owner_id = :ownerId AND created_at >= :since
            """)
        long sumOriginalBytesSince(@Param("ownerId") UUID ownerId, @Param("since") LocalDateTime since);

    /** Stored bytes of one owner for one media type. */
        record TypeBytes(ak.dev.nibras.app.media.enums.MediaAssetType type, long bytes) {
            public ak.dev.nibras.app.media.enums.MediaAssetType getType() { return type; }
            public long getBytes() { return bytes; }
        }
}

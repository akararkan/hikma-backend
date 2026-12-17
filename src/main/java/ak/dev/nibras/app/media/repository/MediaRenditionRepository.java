package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.entity.MediaRendition.MediaRenditionId;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface MediaRenditionRepository
        extends JdbcRepo<MediaRendition, MediaRenditionId> {

    @Query("SELECT * FROM media_renditions WHERE media_id = :mediaId")
        List<MediaRendition> findByIdMediaId(@Param("mediaId") UUID mediaId);

    /** Bulk variant hydration: one IN-query for a whole page of assets. */
    default List<MediaRendition> findByIdMediaIdIn(java.util.Collection<UUID> mediaIds) {
            return findByIdMediaIdArr(Sql.uuids(mediaIds));
        }

        @Query("SELECT * FROM media_renditions WHERE media_id = ANY(:mediaIds)")
        List<MediaRendition> findByIdMediaIdArr(@Param("mediaIds") UUID[] mediaIds);

    @Modifying
        @Query("DELETE FROM media_renditions WHERE media_id = :mediaId")
        void deleteByIdMediaId(@Param("mediaId") UUID mediaId);

    /**
     * Bucket-reconcile membership check: of these listed object keys, which
     * are referenced by a rendition row? One IN-query per listing batch
     * (backed by {@code idx_rendition_object_key}) instead of a point read
     * per bucket object.
     */
    default java.util.Set<String> findExistingObjectKeys(java.util.Collection<String> keys) {
            return new java.util.HashSet<>(findExistingObjectKeysArr(Sql.strings(keys)));
        }

        @Query("SELECT DISTINCT object_key FROM media_renditions WHERE object_key = ANY(:keys)")
        List<String> findExistingObjectKeysArr(@Param("keys") String[] keys);
}

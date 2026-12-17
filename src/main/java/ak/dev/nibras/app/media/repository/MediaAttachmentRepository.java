package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.media.entity.MediaAttachment;
import ak.dev.nibras.app.media.entity.MediaAttachment.MediaAttachmentId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface MediaAttachmentRepository
        extends JdbcRepo<MediaAttachment, MediaAttachmentId> {

    @Query("SELECT * FROM media_attachments WHERE asset_id = :assetId")
        List<MediaAttachment> findByIdAssetId(@Param("assetId") UUID assetId);

    @Modifying
        @Query("DELETE FROM media_attachments WHERE asset_id = :assetId")
        void deleteByIdAssetId(@Param("assetId") UUID assetId);
}

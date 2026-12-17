package ak.dev.nibras.app.admin.moderation;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;

import java.util.UUID;

/** Write-side store for evidence snapshots (see {@link ModerationRecorder}). */
public interface ModerationEvidenceRepository extends JdbcRepo<ModerationEvidence, UUID> {
}

package ak.dev.nibras.app.admin.moderation;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;

import java.util.UUID;

/** Write-side store for the moderation decision log (see {@link ModerationRecorder}). */
public interface ModerationDecisionRepository extends JdbcRepo<ModerationDecision, UUID> {
}

package ak.dev.nibras.app.moderation.workflow;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * Body of an outbox event / queue message. No media travels on it: the worker re-reads the stored asset, so a replay
 * after a model upgrade scores exactly what is stored. {@code jobVersion} ties the message to its {@code moderation_jobs}
 * row — that pair is the idempotency key.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WorkflowScanMessage(UUID assetId, int jobVersion, boolean recheck) {
    public static final String EVENT_SCAN = "MEDIA_SCAN_REQUESTED";
}

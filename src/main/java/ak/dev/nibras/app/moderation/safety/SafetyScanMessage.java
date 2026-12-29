package ak.dev.nibras.app.moderation.safety;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * Work item of the ShieldGemma lane. No image bytes travel on the queue: the worker re-reads the asset from storage,
 * so a replay after a model upgrade scores exactly what is stored.
 *
 * @param attempt  1-based delivery attempt; the worker bumps it on each retry publish
 * @param recheck  true for a report / admin re-scan: runs even if the asset was already decided
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SafetyScanMessage(UUID assetId, int attempt, boolean recheck) {}

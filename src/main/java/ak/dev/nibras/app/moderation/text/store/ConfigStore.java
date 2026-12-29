package ak.dev.nibras.app.moderation.text.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code mod_text_config}: the global row {@code '*'} and one row per surface, versioned, every change audited. */
public interface ConfigStore {

    record Surface(String mode, int rolloutPercent) {
    }

    /** What the table says now. {@code thresholdsJson} may be null (the starting numbers of {@code TextMod} apply). */
    record Snapshot(long version, String thresholdsJson, boolean guardEnabled, boolean guardAllUncovered, double guardFrom, int strikeDays,
                    Map<String, Surface> surfaces, Instant updatedAt, UUID updatedBy) {
    }

    /** One audit row: when, who and the new state as JSON (modes, percents, numbers; never text). */
    record AuditRow(Instant at, UUID by, String afterJson) {
    }

    Snapshot load();

    /**
     * Writes the whole new state in one transaction if the stored version still equals {@code expectedVersion}; the new version is the old plus one.
     * Writes an audit row (before and after as JSON, never text).
     *
     * @return the new version, or -1 when {@code expectedVersion} is stale
     */
    long save(long expectedVersion, Snapshot next, UUID by, String beforeJson, String afterJson, Instant now);

    List<AuditRow> history(int limit);
}

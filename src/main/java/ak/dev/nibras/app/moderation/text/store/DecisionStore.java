package ak.dev.nibras.app.moderation.text.store;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * One row per decision, and never any text: a score bucket (0 to 10), the language, the action, the reasons, the versions and a keyed 16-byte hash
 * (BRIEF 5.8). {@code entityType} + {@code entityRef} are ids of the item (null for an advisory check before posting).
 */
public interface DecisionStore {

    record Row(UUID id, Instant createdAt, UUID userId, String surface, String lang, String action, List<String> reasons, Integer scoreBucket,
               String guardVerdict, int lexiconHits, boolean review, boolean appealable, String strike, boolean supportCard, boolean rescan,
               String modelVersion, String configVersion, byte[] textHash, String entityType, String entityRef, Integer revision, UUID caseId,
               String topCategory) {
        public Row withCaseId(UUID id2) {
            return new Row(id, createdAt, userId, surface, lang, action, reasons, scoreBucket, guardVerdict, lexiconHits, review, appealable, strike,
                    supportCard, rescan, modelVersion, configVersion, textHash, entityType, entityRef, revision, id2, topCategory);
        }
    }

    /** One count of the stats screen: a week (Monday, UTC), a language, an action and a surface. Counts only. */
    record StatRow(String week, String lang, String action, String surface, long count) {
    }

    void insert(Row row);

    Optional<Row> find(UUID id);

    /** The decisions of one person that matter to them (limit, hold, block, escalate on a real item), newest first. */
    List<Row> listForUser(UUID userId, Instant since, Instant before, int limit);

    /** The newest decision of one item. */
    Optional<Row> latestForEntity(String entityType, String entityRef);

    void attachCase(UUID decisionId, UUID caseId);

    /** This decision was made by the rescan lane and changed an item that already existed (a late hold, a late block): only such a decision can be released later. */
    void markRaised(UUID decisionId);

    boolean raised(UUID decisionId);

    /** Decisions that asked for a rescan (a signal was missing) since {@code since}, oldest first, on a real item. */
    List<Row> rescanCandidates(Instant since, Instant before, int limit);

    void clearRescan(UUID decisionId);

    /** Deletes the person's decisions (reviews, appeals and strikes go by cascade) except those with a review under legal hold. */
    int deleteForUser(UUID userId);

    /** Deletes decisions older than {@code before} except those with a review under legal hold. */
    int deleteOlderThan(Instant before);

    List<StatRow> stats(int weeks);
}

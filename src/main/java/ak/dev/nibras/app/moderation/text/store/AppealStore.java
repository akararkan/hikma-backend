package ak.dev.nibras.app.moderation.text.store;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** One appeal per decision (a unique key in the database). */
public interface AppealStore {

    record Row(long id, UUID decisionId, UUID userId, String note, Instant createdAt, String status, UUID reviewer, Instant resolvedAt) {
    }

    /** An open appeal with what the reviewer needs (the text, when a review copy still exists, comes from the review store). */
    record Item(Row appeal, String surface, String lang, String originalAction, UUID firstReviewer, UUID caseId, String entityType) {
    }

    /** Overturn counts per language for the D14 warning. */
    record LangStat(String lang, long appeals, long overturned) {
    }

    /** @return the new id, or empty when the decision already has an appeal. */
    Optional<Long> insert(UUID decisionId, UUID userId, String note, Instant now);

    Optional<Row> find(long id);

    Optional<Row> findByDecision(UUID decisionId);

    List<Item> listOpen(long afterId, int limit);

    /** Marks an OPEN appeal answered; false when it was not open. */
    boolean resolve(long id, String status, UUID reviewer, Instant now);

    int deleteForUser(UUID userId);

    List<LangStat> overturnByLang(Instant since);

    /** Open appeals: how many and the age in minutes of the oldest. */
    long[] openCountAndOldestMinutes(Instant now);
}

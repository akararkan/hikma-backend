package ak.dev.nibras.app.moderation.text.store;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** The only place a copy of a text lives: for texts that need a person, at most 30 days (the database refuses more unless legal hold). */
public interface ReviewStore {

    /** A review joined with what the reviewer needs from its decision (no text unless {@code includeText}). */
    record Item(long id, UUID decisionId, int priority, String text, Instant createdAt, Instant expiresAt, boolean legalHold, String status,
                UUID reviewer, Instant resolvedAt, String lang, String surface, String action, Integer scoreBucket, String topCategory,
                String guardVerdict, UUID userId, UUID caseId, String entityType, String strike) {
    }

    /** Where the next page of the open queue starts: after this priority and id. */
    record Cursor(int priority, long id) {
        public String encode() {
            return priority + ":" + id;
        }

        public static Cursor decode(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                String[] p = raw.split(":");
                return p.length == 2 ? new Cursor(Integer.parseInt(p[0]), Long.parseLong(p[1])) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    record QueueAge(int priority, long count, Long oldestMinutes) {
    }

    long insert(UUID decisionId, int priority, String text, Instant now, Instant expiresAt);

    Optional<Item> find(long id, boolean includeText);

    Optional<Item> findByDecision(UUID decisionId);

    /** The open review of the most urgent decision about this item, if there is one (one item has at most one open review). */
    Optional<Item> openForEntity(String entityType, String entityRef);

    /** Open items (WITH their text: the service withholds it for priority 1) in the languages given ({@code null} = every language) and priorities given, priority first, then oldest first. */
    List<Item> openQueue(Set<String> langs, Set<Integer> priorities, Cursor after, int limit);

    /** Marks an OPEN review resolved; false when it was not open. */
    boolean resolve(long id, String status, UUID reviewer, Instant now);

    void setLegalHold(long id, boolean hold);

    /** Deletes expired copies (never a legal hold); returns how many. */
    int purgeExpired(Instant now);

    /** Deletes the copies of one person (never a legal hold). */
    int deleteForUser(UUID userId);

    List<QueueAge> queueAges(Instant now);
}

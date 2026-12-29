package ak.dev.nibras.app.moderation.text.store;

import ak.dev.nibras.app.moderation.text.rules.TextMod;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The word list in the database. Entries live in {@code mod_lexicon} (always two different people); a new entry or an edit is first a row of
 * {@code mod_lexicon_proposal}. The words are not text of any user, but they are still never logged.
 */
public interface LexiconStore {

    /** A live or disabled entry. */
    record Entry(long id, String term, String lang, String category, int severity, String match, boolean active, UUID addedBy, UUID approvedBy,
                 Instant addedAt) {
    }

    record Proposal(long id, String term, String lang, String category, int severity, String match, Long replacesId, String state, UUID addedBy,
                    Instant createdAt, UUID decidedBy) {
    }

    /** Every ACTIVE entry (what the matcher uses). */
    List<TextMod.LexEntry> activeEntries();

    List<Entry> entries(boolean active, String lang, long afterId, int limit);

    List<Proposal> proposals(String state, String lang, long afterId, int limit);

    long addProposal(String term, String lang, String category, int severity, String match, Long replacesId, UUID addedBy, Instant now);

    Optional<Proposal> findProposal(long id);

    Optional<Entry> findEntry(long id);

    /**
     * Approves a pending proposal by a DIFFERENT person: copies it into the list (or re-activates a disabled twin), and disables the entry it
     * replaces. All in one transaction.
     *
     * @return false when the proposal was not pending
     */
    boolean approve(long proposalId, UUID approver, String skeleton, Instant now);

    /** Rejects a pending proposal; false when it was not pending. */
    boolean reject(long proposalId, UUID by, Instant now);

    /** The author takes back their own pending proposal (deleted); false when it was not theirs or not pending. */
    boolean withdraw(long proposalId, UUID by);

    /** Disables a live entry; false when it was not active. */
    boolean disable(long entryId, UUID by, Instant now);
}

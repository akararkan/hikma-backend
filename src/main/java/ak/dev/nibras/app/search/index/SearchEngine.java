package ak.dev.nibras.app.search.index;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The storage / index technology behind search (spec rule 4). All ranking policy lives above this interface, so the
 * engine can change — PostgreSQL full-text + trigram today, a dedicated engine later — without touching it.
 */
public interface SearchEngine {

    /** Everything an engine needs to store one searchable item. Text is supplied raw AND normalized (strict and loose). */
    record IndexDocument(
            String contentType, UUID contentId, UUID authorId, long version, String postType,
            String language, double languageConfidence,
            String caption, String tagsText, String ocr, String asr, String alt, String place,
            String tagsStrict, String tagsLoose, String captionStrict, String captionLoose,
            String ocrAsrStrict, String ocrAsrLoose, String altPlaceStrict, String altPlaceLoose,
            String visibility, Instant publishedAt, String thumbnailUrl, Integer durationSec,
            double quality, double spam, String spamReasons, String dupKey, Map<String, String> enrichmentState) { }

    /** A retrieved item with its lexical evidence; ranking features are added later by the ranker. */
    record Candidate(
            String contentType, UUID contentId, UUID authorId, String postType, String language,
            String caption, String tagsText, String ocr, String asr, String alt, String place,
            Instant publishedAt, String thumbnailUrl, Integer durationSec, double quality, double spam, String spamReasons,
            String dupKey, Map<String, String> enrichmentState,
            double strictRank, double looseRank, double fuzzyRank, Integer bestTagPosition, String source) { }

    enum Stage { STRICT_AND, OR, FUZZY }

    /**
     * @param strictTokens content tokens (strict); looseTokens parallel loose forms
     * @param phrases      quoted phrases, strict-normalized
     * @param excludes     tokens that must NOT occur
     * @param tagIds       tags the query resolves to (alias / loose resolved by the caller)
     * @param fuzzyTerms   vocabulary corrections used by the FUZZY stage
     */
    record EngineQuery(Stage stage, List<String> strictTokens, List<String> looseTokens, List<String> phrases, List<String> excludes,
                       Set<Long> tagIds, List<String> fuzzyTerms, Set<String> contentTypes, Set<String> postTypes,
                       Instant since, String language, UUID viewer, int limit) { }

    void upsert(IndexDocument doc);

    /** Removes the item. Idempotent. */
    void delete(String contentType, UUID contentId);

    List<Candidate> searchCandidates(EngineQuery query);

    /** Latest items of one author (approved only) — the content block of a person search. */
    List<Candidate> byAuthor(UUID author, UUID viewer, int limit);

    /** Items carrying the tag (approved, visible items only). */
    long countByTag(long tagId);

    /** Nearest vocabulary terms (trigram) — spelling correction and the fuzzy stage. */
    List<String> similarTerms(String term, int limit, double minSimilarity);

    /** Document frequency per term, for "is this word known?" checks. */
    Map<String, Integer> documentFrequency(List<String> terms);

    long documentCount();

    Health health();

    record Health(boolean up, String engine, long documents, boolean trigramAvailable, String detail) { }
}

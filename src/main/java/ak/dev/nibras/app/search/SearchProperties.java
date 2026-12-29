package ak.dev.nibras.app.search;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every weight, threshold and limit of the tag &amp; search engine (spec rule 5: configuration, versioned, never constants).
 * Bound from {@code nibras.search.*}. Defaults are the spec's starting values — hypotheses to be tuned on the judged set.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.search")
public class SearchProperties {

    /** Master switch: when false, no indexing hooks fire and the v2 endpoints answer 503 (the legacy search is untouched). */
    private boolean enabled = true;
    /** {@code pg} (default, PostgreSQL FTS + trigram). The port allows a dedicated engine later — see docs/search/TAG_SEARCH.md. */
    private String engine = "pg";
    private Index index = new Index();
    private Limits limits = new Limits();
    private Ranking ranking = new Ranking();
    private Suggest suggest = new Suggest();
    private Trending trending = new Trending();
    private Privacy privacy = new Privacy();
    private Enrichment enrichment = new Enrichment();
    private Tags tags = new Tags();
    private Sensitive sensitive = new Sensitive();
    private CrossScript crossScript = new CrossScript();

    @Getter @Setter
    public static class Index {
        /** Content types written to the index (the owner decision: Stories, comments, private content are not). */
        private List<String> contentTypes = new ArrayList<>(List.of("POST", "REEL"));
        /** FOLLOWERS-only posts are indexed only when this is on (default off: private-account content is not searchable). */
        private boolean indexFollowersOnly = false;
        /** Comment text as a search layer (spec: speculative, off). */
        private boolean commentText = false;
        /** Queue consumer concurrency for index maintenance. */
        private int consumers = 2;
        private int reconcileBatch = 500;
        /** Documents repaired per nightly pass before it stops and reports. */
        private int reconcileMaxRepairs = 5000;
        /** Throttle for a full reindex (documents per second). */
        private int reindexPerSecond = 200;
        private int maxRetries = 5;
    }

    @Getter @Setter
    public static class Limits {
        private int maxQueryLength = 100;
        private int defaultPageSize = 20;
        private int maxPageSize = 50;
        private int candidateCount = 400;
        private int minCandidatesBeforeRelax = 30;
        private int snapshotTtlSeconds = 600;
        /** Page depth cap (anti-scraping). */
        private int maxPages = 20;
        private int searchRatePerMinute = 60;
        private int suggestRatePerMinute = 240;
        private int feedbackRatePerMinute = 30;
        private int feedbackBatchMax = 100;
    }

    /** One ranking version = one set of weights. {@code activeVersion} is the kill switch: set it back to the previous one. */
    @Getter @Setter
    public static class Ranking {
        private int activeVersion = 1;
        private Map<Integer, Weights> versions = new LinkedHashMap<>(Map.of(1, new Weights()));

        public Weights active() { return versions.getOrDefault(activeVersion, new Weights()); }
    }

    @Getter @Setter
    public static class Weights {
        // relevance block (spec §7.2)
        private double wText = 0.30, wTag = 0.12, wSem = 0.10;
        // quality block
        private double wEng = 0.20, wQual = 0.06;
        // context block
        private double wFresh = 0.08, wSoc = 0.06, wPers = 0.08;
        /** Relevance gate: an item needs at least one of these to be eligible at all. */
        private double minText = 0.04, minTag = 0.30, minSem = 0.55;
        /** Agreement multiplier: one layer → min, three or more layers → max. */
        private double agreementMin = 0.95, agreementMax = 1.15;
        /** Strict matches outrank loose ones by this factor. */
        private double looseFactor = 0.70, aliasFactor = 0.85, fuzzyFactor = 0.45;
        /** Field boosts (spec §5.1). */
        private double boostTags = 1.0, boostCaption = 1.0, boostOcr = 0.9, boostAsr = 0.9, boostAlt = 0.7, boostPlace = 0.5, boostAuthor = 0.8;
        /** Maximum reduction a spam score can apply (spec: up to 0.6). */
        private double spamMaxPenalty = 0.6;
        // evidence-smoothed engagement
        private double engAlpha = 50;
        private double engMinViews = 20;
        // freshness half-lives, days
        private double halfLifeEvergreenDays = 90, halfLifeTimeSensitiveDays = 2;
        // diversity
        private int perCreatorCap = 2;
        // new-content test pool
        private double testPoolShare = 0.12;
        private int testPoolMaxAgeHours = 72;
        private int testPoolStage1Impressions = 50, testPoolStage2Impressions = 300;
        private double testPoolBaselineCtr = 0.05;
        // light personalization: total effect is capped
        private double persCap = 0.25;
        private double persLanguage = 0.5, persFollowedTag = 0.3, persInterest = 0.2;
        // search-feedback (position-bias corrected) bonus, bounded
        private double feedbackMaxBonus = 0.15;
        private int feedbackMinImpressions = 30;
    }

    @Getter @Setter
    public static class Suggest {
        private int limit = 10;
        private int cacheSeconds = 60;
        /** A popular query is suggested only when this many distinct users searched it in the window (k-anonymity style). */
        private int minDistinctUsers = 5;
        private int windowDays = 7;
        private int recentLimit = 5;
        private int refreshMinutes = 10;
    }

    @Getter @Setter
    public static class Trending {
        private int windowHours = 3;
        private int baselineDays = 7;
        private int minPosts = 5;
        private int minAuthors = 3;
        /** One account contributes at most this many posts to a tag's velocity (anti-manipulation). */
        private int perAccountCap = 2;
        /** Hold a tag when this share of its recent authors are brand-new accounts. */
        private double newAccountShare = 0.7;
        private int newAccountHours = 48;
        private double minScore = 1.5;
        private int limit = 20;
        private int refreshMinutes = 10;
        /** Auto-approve clean candidates; false = every new trending tag waits for an admin. */
        private boolean autoApprove = true;
    }

    @Getter @Setter
    public static class Privacy {
        private int queryLogRetentionDays = 90;
        private int feedbackRetentionDays = 90;
        private int historyMax = 50;
        private int hashRotationDays = 30;
        /** Secret for the rotating salted user hash. Empty = a random one per process (hashes then change on restart). */
        private String hashSecret = "";
    }

    @Getter @Setter
    public static class Enrichment {
        /** Per-layer switches. OCR and ASR are OFF unless a provider is configured and measured good enough. */
        private boolean language = true;
        private boolean ocr = false;
        private boolean asr = false;
        private boolean autoTags = true;
        /** {@code none} | {@code tesseract}. */
        private String ocrProvider = "none";
        /** {@code none} (no ASR engine is installed). */
        private String asrProvider = "none";
        private double ocrMinConfidence = 60;
        private double asrMinConfidence = 0.80;
        /** ASR runs only for languages whose measured word-error-rate passed the gate (empty = none). */
        private List<String> asrLanguages = new ArrayList<>();
        private List<String> ocrLanguages = new ArrayList<>(List.of("en"));
        private int maxOcrFrames = 6;
        private int concurrency = 1;
        private int maxAttempts = 3;
    }

    @Getter @Setter
    public static class Tags {
        private int maxPerItem = 30;
        private boolean followEnabled = true;
        /** What happens to a BANNED tag on a new post: {@code DROP} (tag removed, post kept) | {@code REVIEW} (post sent to moderation). */
        private String bannedAction = "DROP";
        /** A tag created less than a day ago with this many posts in an hour goes to review (not suggested / trending until approved). */
        private int pendingReviewPostsPerHour = 50;
        private int relatedMinSupport = 3;
        private int relatedLimit = 10;
    }

    /** Sorani Arabic-script <-> Latin query expansion (§4.2, optional). OFF: the shipped table is a DRAFT needing native review. */
    @Getter @Setter
    public static class CrossScript {
        private boolean enabled = false;
        private String table = "search/transliteration/ckb-arabic-latin.v0-DRAFT.tsv";
        /** Variants per token (ambiguous letters branch). */
        private int maxVariants = 4;
    }

    @Getter @Setter
    public static class Sensitive {
        /** Strict-normalized terms. EMPTY by default: the list and the wording are an owner decision made with qualified advice. */
        private List<String> terms = new ArrayList<>();
    }
}

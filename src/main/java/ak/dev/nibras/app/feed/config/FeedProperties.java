package ak.dev.nibras.app.feed.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Every weight, threshold and percentage of the personalized feed
 * (Nibras_Personalized_Feed_Algorithm_Enhanced.md). The spec calls them
 * <i>initial hypotheses</i> (rule 6): they are configuration, never constants,
 * so offline evaluation and A/B tests can move them without a redeploy of code.
 * Defaults below are the values written in the spec; the section each one comes
 * from is noted next to it.
 *
 * <p>Bound from {@code app.feed.*}.</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "app.feed")
public class FeedProperties {

    /** Master switch for the v2 pipeline; when false the legacy ranked feed answers. */
    private boolean enabled = true;
    private Social social = new Social();
    private Ranking ranking = new Ranking();
    private Mix mix = new Mix();
    private Session session = new Session();
    private Reels reels = new Reels();
    private Trending trending = new Trending();
    private Timeline timeline = new Timeline();
    private Paging paging = new Paging();
    private Shares shares = new Shares();

    // ═══════════════════════════════════════════════════════════════════════
    //  §3  Social graph and social proof
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Social {
        /** SOCIAL_PROOF_INCLUDE_FOLLOWERS (§3.1). */
        private boolean includeFollowers = true;

        // tier weights (§3.1)
        private double tierCloseFriend = 1.2;
        private double tierMutual      = 1.0;
        private double tierFollowing   = 0.8;
        private double tierFollower    = 0.4;

        // action weights (§3.3)
        private double wComment        = 1.0;
        private double wReply          = 0.7;
        private double wShareCaption   = 0.9;
        private double wShareNoCaption = 0.8;
        private double wReaction       = 0.55;
        private double wLike           = 0.5;
        private double wAnswer         = 0.9;

        /** Social window W (§3.6): hours an action stays eligible as context. */
        private int windowHoursGeneral  = 72;
        private int windowHoursResearch = 168;
        private int windowHoursBreaking = 24;

        /** Social-action half-life H (§3.7). */
        private double halfLifeHoursGeneral   = 24;
        private double halfLifeHoursEvergreen = 72;
        /** Saturation: ten friends liking must not outrank one close friend's comment. */
        private double tau = 1.0;

        /** Actors named in a headline; the rest become "and N others" (§3.6.4). */
        private int maxNamedActors = 2;
        /** Viewer's top K relationship-strength actors scanned at feed time (§8). */
        private int topActorsK = 200;

        // RelStrength coefficients (§3.2) — hand-set, learned later
        private double b0 = -0.6;
        private double bMutual = 1.2;
        private double bOut = 0.55;
        private double bIn = 0.35;
        private double bVisits = 0.2;
        private double bCommunities = 0.8;
        private double bMutualConnections = 0.9;
        private double interactionHalfLifeDays = 30;

        // guardrails (§3.7)
        /** Friend-activity share of For You slots (20–25%). */
        private double slotBudget = 0.25;
        private int maxConsecutive = 2;
        /** One actor may headline at most this many stories per feed session. */
        private int actorHeadlineCap = 2;
        private int resurfaceCooldownHours = 24;
        /** Relevance floor for stories from authors the viewer does not follow. */
        private double thetaTopic = 0.20;
        private double thetaRel   = 0.30;
        private double qualityRiskMax = 0.50;

        // sensitive-topic suppression (§3.4): policy-defined, admin-editable by config
        private List<String> sensitiveTopicSlugs = new ArrayList<>();
        private List<Integer> sensitiveTopicIds = new ArrayList<>();
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  §10–13  Ranking
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Ranking {
        /** VALUE = multi-task value model (§12.1); RULES = transparent phase-4 formula (§12.4). */
        private String model = "VALUE";
        private String modelVersion = "rules-v1";

        // §12.2 initial weights
        private double wLike = 1.0;
        private double wComment = 4.0;
        private double wShare = 5.0;
        private double wSave = 4.0;
        private double wCompleteWatch = 3.0;
        private double wFollowAuthor = 4.0;
        private double wTopic = 3.0;
        private double wRelationship = 2.0;
        private double wFreshness = 1.0;
        private double wSocial = 2.5;
        private double wHide = -8.0;
        private double wSkip = -1.5;
        private double wQualityRisk = -6.0;

        // §12.4 rule-based formula
        private double ruleTopic = 3.0;
        private double ruleCreator = 2.0;
        private double ruleSocial = 2.5;
        private double ruleEngagement = 1.0;
        private double ruleFreshness = 1.0;

        /** Bayesian pseudo-count in qualified impressions (§10). */
        private double alpha = 50;

        // priors by comparable posts (§10): per qualified impression
        private double priorLike = 0.040;
        private double priorComment = 0.008;
        private double priorShare = 0.004;
        private double priorSave = 0.006;
        private double priorComplete = 0.30;
        private double priorFollow = 0.002;
        private double priorHide = 0.004;
        private double priorSkip = 0.35;

        // §11 freshness half-lives (hours)
        private double halfLifeBreaking  = 3;
        private double halfLifeDiscussion = 18;
        private double halfLifeGeneral   = 42;
        private double halfLifeReel      = 60;
        private double halfLifeEvergreen = 14 * 24;
        /** Evergreen content never reaches zero (§11). */
        private double evergreenFloor = 0.15;

        /** A post the viewer already opened keeps this fraction of its score. */
        private double seenDamp = 0.15;
        /** Exploration lift for untested new posts, / (1 + qualified impressions). */
        private double exploreBonus = 0.75;
        /** Pre-ranker keeps this many candidates for the full ranker (§12.3). */
        private int preRankKeep = 300;
        /** Z for lower/upper confidence bounds (1.645 ≈ 95% one-sided). */
        private double z = 1.645;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  §16  Feed composition (soft targets) and diversity
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Mix {
        private double followed  = 0.40;
        private double friend    = 0.20;
        private double interest  = 0.20;
        private double reelsUnit = 0.10;
        private double fresh     = 0.07;
        private double trending  = 0.03;
        /** How hard a category deficit pulls a candidate up (soft target strength). */
        private double deficitGain = 0.6;
        private int maxAuthorRun = 2;
        /** Penalty per repeat of the same topic / format within the last 5 slots. */
        private double topicRepeatPenalty = 0.10;
        private double formatRepeatPenalty = 0.06;
        /** Reels unit size (§16: carousel of 3–5 Reels). */
        private int reelsUnitMin = 3;
        private int reelsUnitMax = 5;
        /** A Reels unit at most once per this many stories. */
        private int reelsUnitEvery = 10;
        private int pageSize = 20;
        /**
         * For You only: the share of every page reserved for the NEWEST public posts (chronological, whoever wrote them),
         * so a new post appears even when it has no engagement yet. 0 turns it off. (docs/feed-tabs/BACKEND.md)
         */
        private double latestShare = 0.25;
        /** How many newest public posts For You reads per page to fill those slots (and to never be empty). */
        private int latestPool = 40;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Followed timeline read-through (Following tab and the followed part of For You)
    // ═══════════════════════════════════════════════════════════════════════
    /** Keeps a page near its size when the first pass is thin (everything it found was filtered, seen or already delivered). */
    @Getter @Setter
    public static class Paging {
        /** Extra passes after the first one, each continuing from the previous pass's cursor. 0 turns the refill off. */
        private int maxRefills = 6;
        /** Stop refilling after this long, whatever the count. */
        private long refillBudgetMs = 2500;
        /** For You and Friends refill when fewer than this share of the page came back; Following always fills the page. */
        private double minFill = 0.75;
    }

    @Getter @Setter
    public static class Timeline {
        /**
         * When the viewer's {@code feed_by_user} slice is thinner than the page (posts that were never fanned out, e.g. seeded
         * data, a dropped fanout, an old follow), the followed authors' newest rows are read from {@code posts_by_author}.
         */
        private boolean pullEnabled = true;
        /** At most this many followed authors are read (strongest relationships first). */
        private int pullMaxAuthors = 150;
        /** Newest rows read per author per page. */
        private int pullPerAuthor = 8;
        /** Concurrent read groups (the authors are split into this many sequential groups on the shared executor). */
        private int pullParallelism = 8;
        /** The whole pull gives up after this long and serves what finished. */
        private long pullTimeoutMs = 1500;
        /** The pull is switched off for {@code pullBreakerOpenMs} after this many consecutive failed or timed-out pulls. */
        private int pullBreakerFailures = 3;
        private long pullBreakerOpenMs = 30_000;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Share signals (a post sent in a message, a post put on a story)
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Shares {
        /** Master switch for counting message and story shares as a share signal. */
        private boolean enabled = true;
        /**
         * Weight of one counted share by kind, in units of an ordinary share (1.0). It scales the learned interest and the
         * creator affinity the sharer gives the post; the public share count itself moves by one per counted share.
         * 0 turns that kind off.
         */
        private double messageWeight = 1.0;
        private double storyWeight = 1.0;
        /** Counted shares per person per day, all kinds together: a share spree stops counting after this many. */
        private int maxPerUserPerDay = 30;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Feed session state (Redis) and impressions
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Session {
        private int sessionTtlMinutes = 30;
        private int seenTtlDays = 30;
        private int seenMaxPerUser = 5000;
        /** Qualified impression (§7): ≥50% visible for ≥1s, or media playing ≥2s. */
        private int qualifiedVisiblePct = 50;
        private int qualifiedVisibleMs = 1000;
        private int qualifiedPlayMs = 2000;
        /** Redis feed-candidate cache lifetime (seconds). */
        private int feedCacheSeconds = 120;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  §14  Reels engine
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Reels {
        private int batchSize = 10;
        private int prefetch = 2;
        private int retrievalMax = 1500;
        private int preRankKeep = 300;
        private int fullRankKeep = 50;

        // §14.3 retrieval shares
        private double shareEmbedding = 0.35;
        private double shareFollowed  = 0.15;
        private double shareSocial    = 0.15;
        private double shareItemItem  = 0.10;
        private double shareTopic     = 0.10;
        private double shareTrending  = 0.05;
        private double shareExplore   = 0.10;

        // §14.4 definitions
        private int qualifiedStartMs = 1000;
        private int qualifiedViewMs = 2000;
        private int shortReelMs = 4000;
        private double completionRatio = 0.95;
        private int fastSkipMs = 1500;
        /** Follow within this window after watching counts as "follow after watching". */
        private int followAfterWatchSeconds = 60;
        /** Duration buckets in seconds (upper bounds): 0–15, 15–30, 30–60, 60–180, 180+. */
        private List<Integer> durationBucketsSec = new ArrayList<>(List.of(15, 30, 60, 180));

        // §14.5 ReelValue weights
        private double wWatchRatio = 1.0;
        private double wComplete = 1.5;
        private double wReplay = 1.2;
        private double wLike = 1.0;
        private double wComment = 2.0;
        private double wShare = 2.0;
        private double wSave = 1.5;
        private double wFollow = 2.5;
        private double wSocial = 0.8;
        private double wTopic = 0.6;
        private double wFresh = 0.3;
        private double wFastSkip = -3.0;
        private double wHide = -6.0;
        private double wReport = -10.0;
        private double wQuality = -4.0;
        private double halfLifeHours = 60;
        private double halfLifeBoostedHours = 72;

        // §14.6 test-pool ramp
        private int stage1Audience = 100;
        private int stage2Audience = 1000;
        private int stage3Audience = 10000;
        private int stage4Audience = 50000;
        /** Share of seed audience that is random exploration (stage 1). */
        private double seedRandomShare = 0.20;
        /** Rising report/hide rate that holds a Reel for moderation. */
        private double holdReportRate = 0.01;
        private double holdHideRate = 0.08;
        private int holdMinImpressions = 30;
        /** Stage-1 test slots one creator may consume per day (§14.6). */
        private int creatorDailyTestSlots = 3;
        /** Baseline prior used until the cohort has data. */
        private double baselineCompletion = 0.30;
        private double baselineShare = 0.010;
        private double baselineSave = 0.012;
        private double baselineFollow = 0.004;
        private int cohortMinSamples = 200;

        // §14.7 cold start
        private double coldStartExploration = 0.35;
        private double sessionEmaAlpha = 0.30;
        private int coldStartReels = 20;

        // §14.8 friends
        private int friendSlotEvery = 6;

        // §14.9 sequencing
        private int maxPerCreatorInTen = 2;
        private int maxTopicRun = 3;
        private int maxTopicRunEngaged = 5;
        private int explorationSlotEvery = 6;
        private int longReelSec = 60;
        private int maxLongRun = 2;
        private int seenRetentionDays = 30;

        // §14.10 wellbeing
        private int breakNudgeMinutes = 50;
        private int minorBreakNudgeMinutes = 30;
        private int lateNightStartHour = 23;
        private int lateNightEndHour = 5;
        /** Minimum rank value for filler; below this an "all caught up" is returned. */
        private double fillerFloor = 0.15;
        private int nextBatchCacheSeconds = 120;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  §18  Trending
    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Trending {
        private int windowHours = 24;
        private int minUniqueEngagers = 5;
        private int poolSize = 200;
        /** Normalised velocity cap so a tiny audience cannot game the ratio. */
        private double velocityCap = 5.0;
    }
}

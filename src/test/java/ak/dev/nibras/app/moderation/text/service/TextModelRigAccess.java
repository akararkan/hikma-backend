package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** Gives tests outside this package (the controller test) the rig and its fakes without making them public. */
public final class TextModelRigAccess {

    private final TextModRig rig = new TextModRig();
    private static final String LISTED = "alphaword";

    public TextModerationService service() {
        return rig.service;
    }

    public TextAppealService appeals() {
        TextModFakes.Strikes strikes = rig.strikes;
        return new TextAppealService(rig.appeals, rig.decisions, rig.reviews, rig.strikeService, (c, a, r, u) -> { }, new TextNotices() {
            @Override
            public void appealAnswered(UUID userId, boolean overturned) {
            }

            @Override
            public void reviewOverturned(UUID userId) {
            }
        }, rig.metrics, rig.clock);
    }

    public TextModMetrics metrics() {
        return rig.metrics;
    }

    public void score(double v) {
        rig.model.score = v;
    }

    public void modelThrows() {
        rig.model.throwOnClassify = true;
    }

    public void enforce() {
        rig.configStore.all("enforce", 100);
        rig.settle();
    }

    public void listed(String category) {
        rig.lexiconStore.live(LISTED, "any", category, 3, "word");
        rig.settle();
    }

    public String listedWord() {
        return LISTED;
    }

    public void decisionsFail() {
        rig.decisions.failInsert = true;
    }

    public void modelWorks() {
        rig.model.throwOnClassify = false;
    }

    public void advance(java.time.Duration d) {
        rig.clock.advance(d);
        rig.config.invalidate();
        rig.lexicon.invalidate();
    }

    public ak.dev.nibras.app.moderation.text.store.ReviewStore reviews() {
        return rig.reviews;
    }

    public ak.dev.nibras.app.moderation.text.store.DecisionStore decisions() {
        return rig.decisions;
    }

    public ak.dev.nibras.app.moderation.text.store.AppealStore appealStore() {
        return rig.appeals;
    }

    public ak.dev.nibras.app.moderation.text.store.StrikeStore strikes() {
        return rig.strikes;
    }

    public long reviewOf(UUID decisionId) {
        return rig.reviews.findByDecision(decisionId).orElseThrow().id();
    }

    /** Runs one comment of {@code user} through the pipeline with the current model and returns the decision id of its worst field. */
    public UUID saveReviewed(UUID user) {
        return saveReviewed(user, Double.NaN, false);
    }

    public UUID saveReviewed(UUID user, double score, boolean useScore) {
        if (useScore) rig.model.score = score;
        TextModerationService.SubmissionResult res = rig.service.evaluate(rig.comment(user, TextModRig.ENGLISH + " " + UUID.randomUUID()), false);
        return res.worst().decisionId();
    }

    public void appeal(UUID user, UUID decisionId) {
        rig.appeals.insert(decisionId, user, "note", rig.clock.instant());
    }

    public java.time.Clock clock() {
        return rig.clock;
    }

    public void mode(String surface, String mode, int percent) {
        rig.configStore.set(surface, mode, percent);
        rig.settle();
    }

    public void liveWord(String category, int severity) {
        rig.lexiconStore.live(LISTED, "any", category, severity, "word");
        rig.settle();
    }

    public void modelDown() {
        rig.model.ready = false;
    }

    public int shadowRows() {
        return (int) rig.decisions.rows.values().stream().filter(d -> d.userId() == null).count();
    }

    public int storedRows() {
        return rig.decisions.rows.size();
    }

    public ak.dev.nibras.app.moderation.text.config.TextModProperties props() {
        return rig.props;
    }

    /** The admin controller over the fakes, with the given allow-lists and auditor. */
    public ak.dev.nibras.app.moderation.text.api.AdminTextModerationController adminController(ak.dev.nibras.app.moderation.text.config.TextModRoles roles,
                                                                                               ak.dev.nibras.app.admin.support.AdminAuditor auditor) {
        TextNotices none = new TextNotices() {
            @Override
            public void appealAnswered(UUID userId, boolean overturned) {
            }

            @Override
            public void reviewOverturned(UUID userId) {
            }
        };
        TextReviewService reviews = new TextReviewService(rig.reviews, rig.decisions, rig.strikeService, (c, a, r, u) -> { }, none, rig.metrics, rig.clock);
        TextAppealService appeals = new TextAppealService(rig.appeals, rig.decisions, rig.reviews, rig.strikeService, (c, a, r, u) -> { }, none, rig.metrics, rig.clock);
        return new ak.dev.nibras.app.moderation.text.api.AdminTextModerationController(roles, reviews, appeals, rig.lexicon, rig.config, rig.decisions, rig.reviews, rig.appeals,
                rig.lexiconStore, rig.configStore, rig.model, rig.hasher, rig.props, auditor, rig.mapper);
    }
}

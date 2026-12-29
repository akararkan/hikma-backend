package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.service.ModerationTextField;
import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import ak.dev.nibras.app.moderation.text.store.StrikeStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Text moderation v2: the pipeline of BRIEF 5.1 around the ported pure core {@link TextMod}. Prepare, cut into pieces, guess the language, match
 * the word list, score every piece, decide, ask the guard once if the decision says so, decide again, then save the decision (no text).
 *
 * <p>Modes of a surface ({@link TextConfigService#effectiveMode}): {@code off} does nothing and writes nothing; {@code shadow} decides and stores a
 * decision that belongs to nobody and acts on nothing; {@code lexicon_only} skips the model and the guard, the word list acts (child safety works
 * with the model down); {@code enforce} acts fully. A model that is down, slow, not ready or odd never blocks, holds or strikes anybody: the score is
 * missing, the decision allows and asks for a rescan, and the word list still counts.</p>
 *
 * <p>Nothing about the text reaches a log or a metric: the log line has the decision id, the surface, the language, the action, the reasons, the score
 * bucket and the two versions, nothing else.</p>
 */
@Slf4j
@Service
public class TextModerationService {

    /** The text could not be checked at all ({@code empty}, {@code too_long}, {@code not_text}, or {@code surface}). */
    public static class InvalidText extends RuntimeException {
        private final String reason;

        public InvalidText(String reason) {
            super(reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    /** What one decision means for the caller. {@code acting} is false for a shadow decision (nothing may be done with it). */
    public record Verdict(String action, UUID decisionId, String messageKey, boolean appealable, boolean supportCard, boolean review, boolean rescan,
                          boolean acting, String surface, String lang, String mode, String hint) {

        /** What clients are told: an escalation is a block (the app never learns it is a child-safety case). */
        public String wireAction() {
            return action.equals("escalate") ? "block" : action;
        }

        public int rank() {
            return TextMod.ACTIONS.indexOf(action);
        }

        public boolean escalated() {
            return action.equals("escalate");
        }
    }

    /** One field of a submission and its verdict. */
    public record FieldVerdict(String fieldName, String surface, Verdict verdict) {
    }

    /**
     * What v2 says about a whole submission. {@code handled} are the fields v2 replaces the old scorer for (their surface is enforced);
     * {@code worst} is the worst ACTING verdict (null when nothing acts); {@code decisionIds} are the stored rows of all fields, to link to the case.
     */
    public record SubmissionResult(List<FieldVerdict> fields, Set<String> handled, Verdict worst, List<UUID> decisionIds) {
        public static final SubmissionResult NONE = new SubmissionResult(List.of(), Set.of(), null, List.of());

        public boolean any() {
            return !fields.isEmpty();
        }
    }

    /** The pure part of one decision, before anything is written. */
    record Computed(String surface, String lang, String text, TextMod.TextDecision decision, Integer scoreBucket, String guardVerdict, int hits,
                    String topCategory, String mode, String modelVersion, String configVersion, byte[] hash, int strikeDays) {
    }

    private final TextConfigService config;
    private final LexiconService lexicon;
    private final TextModel model;
    private final DecisionStore decisions;
    private final ReviewStore reviews;
    private final StrikeStore strikes;
    private final StrikeCounter strikeCounter;
    private final TextHasher hasher;
    private final TextModMetrics metrics;
    private final TextModProperties props;
    private final StaffCheck staff;
    private final RescanSink rescan;
    private final Atomic atomic;
    private final Clock clock;

    @Autowired
    public TextModerationService(TextConfigService config, LexiconService lexicon, TextModelClient model, DecisionStore decisions, ReviewStore reviews,
                                 StrikeStore strikes, StrikeCounter strikeCounter, TextHasher hasher, TextModMetrics metrics, TextModProperties props,
                                 StaffCheck staff, org.springframework.beans.factory.ObjectProvider<RescanSink> rescan, Atomic atomic) {
        this(config, lexicon, model, decisions, reviews, strikes, strikeCounter, hasher, metrics, props, staff, rescan.getIfAvailable(() -> (a, b, c) -> {
        }), atomic, Clock.systemUTC());
    }

    public TextModerationService(TextConfigService config, LexiconService lexicon, TextModel model, DecisionStore decisions, ReviewStore reviews,
                                 StrikeStore strikes, StrikeCounter strikeCounter, TextHasher hasher, TextModMetrics metrics, TextModProperties props,
                                 StaffCheck staff, RescanSink rescan, Atomic atomic, Clock clock) {
        this.config = config;
        this.lexicon = lexicon;
        this.model = model;
        this.decisions = decisions;
        this.reviews = reviews;
        this.strikes = strikes;
        this.strikeCounter = strikeCounter;
        this.hasher = hasher;
        this.metrics = metrics;
        this.props = props;
        this.staff = staff;
        this.rescan = rescan;
        this.atomic = atomic;
        this.clock = clock;
    }

    // ───────────── 1. the advisory check, before posting ─────────────

    /**
     * The answer of {@code POST /moderation/text/check}. Advisory only: the write decides again. Any mode other than {@code enforce} (and a person
     * outside the roll-out) answers {@code allow} with no decision id and does no work at all. No strike, no review copy, no rescan comes out of it.
     *
     * @throws InvalidText for an empty, too long or not-text input, or a surface this endpoint does not take
     */
    public Verdict check(UUID userId, String surface, String raw, String parentId) {
        if (surface == null || !TextSurfaces.checkable(surface)) throw new InvalidText("surface");
        TextMod.Result<String> prepared = TextPrep.prepareShort(raw);
        if (!prepared.ok()) throw new InvalidText(prepared.code());
        String s = parentId != null && !parentId.isBlank() && surface.equals("comment") ? "reply" : surface;
        String mode = config.effectiveMode(s, userId, staff.isStaff(userId));
        if (!mode.equals("enforce")) return allow(s, mode);
        Computed c = compute(s, TextPrep.Prepared.single(prepared.value()), userId, s.equals("reply"), mode, props.getPreflightBudgetMs(), false);
        return commit(c, userId, null, null, false);
    }

    private static Verdict allow(String surface, String mode) {
        return new Verdict("allow", null, null, false, false, false, false, false, surface, "unknown", mode, null);
    }

    // ───────────── 2. a submission (the write endpoints, through ContentModerationService) ─────────────

    /**
     * Decides every text field of a submission whose surface is not {@code off}. Never throws: any failure is "v2 has nothing to say" and the old
     * pipeline goes on. Decisions are written here (a transaction of their own); the strike, the review copy and the rescan only for the worst
     * acting field, so one post never earns two strikes.
     *
     * @param reply the content service says this is a reply (a comment with a parent comment)
     */
    public SubmissionResult evaluate(ModerationSubmission sub, boolean reply) {
        try {
            if (!props.isEnabled() || sub == null || sub.empty()) return SubmissionResult.NONE;
            UUID user = sub.authorId();
            boolean isStaff = user != null && staff.isStaff(user);
            List<Computed> computed = new ArrayList<>();
            List<ModerationTextField> used = new ArrayList<>();
            for (ModerationTextField f : sub.textFields()) {
                String surface = TextSurfaces.of(sub.entityType(), f.name(), reply);
                if (surface == null) continue;
                String mode = config.effectiveMode(surface, user, isStaff);
                if (mode.equals("off")) continue;
                TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(f.text());
                if (!p.ok()) continue;                                              // empty or not text: v2 has no opinion, the old pipeline stays
                long budget = surface.equals("chat") ? props.getChatBudgetMs() : props.getPreflightBudgetMs();
                computed.add(compute(surface, p.value(), user, reply, mode, budget, true));
                used.add(f);
            }
            if (computed.isEmpty()) return SubmissionResult.NONE;

            int worst = -1, worstRank = -1;
            for (int i = 0; i < computed.size(); i++) {
                Computed c = computed.get(i);
                if (!acts(c.mode())) continue;
                int r = TextMod.ACTIONS.indexOf(c.decision().action());
                if (r > worstRank) {
                    worstRank = r;
                    worst = i;
                }
            }
            List<FieldVerdict> out = new ArrayList<>();
            Set<String> handled = new LinkedHashSet<>();
            List<UUID> ids = new ArrayList<>();
            Verdict worstVerdict = null;
            for (int i = 0; i < computed.size(); i++) {
                Computed c = computed.get(i);
                boolean carries = i == worst;
                Verdict v = commit(c, user, sub.entityType().name(), sub.entityRef(), carries);
                out.add(new FieldVerdict(used.get(i).name(), c.surface(), v));
                if (v.decisionId() != null) ids.add(v.decisionId());
                if (c.mode().equals("enforce")) handled.add(used.get(i).name());
                if (carries) worstVerdict = v;
            }
            return new SubmissionResult(out, handled, worstVerdict, ids);
        } catch (RuntimeException e) {
            metrics.count("evaluate.failed");
            log.warn("[MODTEXT] evaluation failed ({}); the old pipeline goes on", e.getClass().getSimpleName());
            return SubmissionResult.NONE;
        }
    }

    /** The names of the fields whose surface is enforced for this author (v2 replaces the old scorer for them, and their text is never kept in a case). */
    public Set<String> enforcedFields(ModerationSubmission sub, boolean reply) {
        try {
            if (!props.isEnabled() || sub == null) return Set.of();
            UUID user = sub.authorId();
            boolean isStaff = user != null && staff.isStaff(user);
            Set<String> out = new LinkedHashSet<>();
            for (ModerationTextField f : sub.textFields()) {
                String surface = TextSurfaces.of(sub.entityType(), f.name(), reply);
                if (surface != null && config.effectiveMode(surface, user, isStaff).equals("enforce")) out.add(f.name());
            }
            return out;
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    private static boolean acts(String mode) {
        return mode.equals("enforce") || mode.equals("lexicon_only");
    }

    // ───────────── the pure part ─────────────

    /** The decision itself: no write. {@code text} is already prepared. */
    Computed compute(String surface, String text, UUID userId, boolean isReply, String mode, long budgetMs, boolean write) {
        return compute(surface, TextPrep.Prepared.single(text), userId, isReply, mode, budgetMs, write);
    }

    /**
     * The decision itself: no write. The word list reads EVERY window of a long text (a hit anywhere counts, whatever the length); the language, the
     * model and the guard read the first window only, so the work stays bounded and a model that fails stays fail-open. The text kept in the result
     * (the review copy and the hash) is the window with the worst word-list hit, or the first window.
     */
    Computed compute(String surface, TextPrep.Prepared prep, UUID userId, boolean isReply, String mode, long budgetMs, boolean write) {
        long started = System.nanoTime();
        TextConfigService.View view = config.view();
        String text = prep.text();
        TextMod.Detected lang = TextMod.detectLanguage(text);
        List<TextMod.LexHit> hits;
        String kept = text;
        if (!prep.windowed()) {
            hits = TextMod.matchLexicon(TextMod.normalizeForMatch(text).tokens(), lexicon.current(), lang.langs());
        } else {
            java.util.Map<String, TextMod.LexHit> merged = new java.util.LinkedHashMap<>();
            TextMod.LexHit worstHit = null;
            for (String w : prep.windows()) {
                List<String> langs = w == text ? lang.langs() : TextMod.detectLanguage(w).langs();
                List<TextMod.LexHit> found = TextMod.matchLexicon(TextMod.normalizeForMatch(w).tokens(), lexicon.current(), langs);
                for (TextMod.LexHit h : found) {
                    merged.putIfAbsent(h.category() + "|" + h.severity() + "|" + h.term(), h);
                    if (worstHit == null || h.severity() > worstHit.severity()) {
                        worstHit = h;
                        kept = w;
                    }
                }
            }
            hits = new ArrayList<>(merged.values());
            hits.sort((a, b) -> a.severity() != b.severity() ? b.severity() - a.severity()
                    : !a.category().equals(b.category()) ? a.category().compareTo(b.category()) : a.term().compareTo(b.term()));
        }

        Double score = null;
        boolean complete = false;
        boolean useModel = !mode.equals("lexicon_only");
        if (useModel) {
            try {
                List<Double> pieces = model.classify(TextMod.chunkText(text), Duration.ofMillis(budgetMs));
                if (pieces != null) {
                    TextMod.Combined comb = TextMod.combineChunks(pieces);
                    score = comb.score();
                    complete = comb.complete();
                }
            } catch (RuntimeException e) {
                metrics.count("model.exception");
            }
        }

        long active = 0;
        if (userId != null) {
            try {
                active = Math.max(0, strikeCounter.activeCount(userId));
            } catch (RuntimeException e) {
                metrics.count("strikes.unreadable");
            }
        }
        TextMod.TextContext ctx = new TextMod.TextContext(isReply || surface.equals("reply") || TextSurfaces.hasMention(text), (double) active);
        TextMod.TextSignals sig = new TextMod.TextSignals(surface, lang.lang(), score, hits, null);
        TextMod.TextDecision d = TextMod.decideText(sig, ctx, view.textConfig());

        TextMod.Guard guard = null;
        if (d.needGuard() && useModel && view.guardEnabled() && !surface.equals("chat")) {            // chat is the light check: no second opinion
            // a preflight has ONE budget (700 ms): the guard gets what is left, at most its own budget; a write may wait the guard budget on top
            long left = (write ? budgetMs + props.getGuardBudgetMs() : budgetMs) - (System.nanoTime() - started) / 1_000_000L;
            long guardMs = Math.min(props.getGuardBudgetMs(), left);
            if (guardMs >= 50) guard = model.guard(text, Duration.ofMillis(guardMs)).orElse(null);       // asked once, never retried
            if (guard != null) d = TextMod.decideText(sig.withGuard(guard), ctx, view.textConfig());
            else d = d.withRescan(true);
        }
        if (useModel && score != null && !complete) d = d.withRescan(true);

        String top = !hits.isEmpty() ? hits.get(0).category() : guardCategory(guard);
        return new Computed(surface, lang.lang(), kept, d, bucket(score), guard == null ? null : guard.verdict(), Math.min(50, hits.size()), top, mode,
                model.modelVersion(), view.versionLabel(), hasher.hash(surface, kept), view.strikeDays());
    }

    static Integer bucket(Double score) {
        if (score == null || !Double.isFinite(score)) return null;
        return (int) Math.max(0, Math.min(10, Math.floor(score * 10)));
    }

    private static String guardCategory(TextMod.Guard g) {
        if (g == null) return null;
        for (String c : g.categories()) {
            switch (c) {
                case "violence" -> {
                    return "threat";
                }
                case "hate", "sexual", "minor_sexual", "self_harm", "harassment" -> {
                    return c;
                }
                default -> {
                }
            }
        }
        return null;
    }

    // ───────────── the write part ─────────────

    /**
     * Saves the decision and what follows from it, and builds the verdict. {@code entityType} is null for an advisory check (the decision is
     * written, with nothing else). A shadow decision is stored without a person and without an item. {@code carries} = this is the worst acting
     * field of the submission: only it gets a review copy, a strike and a rescan.
     */
    Verdict commit(Computed c, UUID userId, String entityType, String entityRef, boolean carries) {
        return commit(c, userId, entityType, entityRef, carries, false);
    }

    /** {@code reported}: a recipient reported the item; the text copy is kept for the reviewer even for chat (30 days at most) and a rescan is asked for. */
    Verdict commit(Computed c, UUID userId, String entityType, String entityRef, boolean carries, boolean reported) {
        return commit(c, userId, entityType, entityRef, carries, reported, true);
    }

    /** Names, usernames and tags are never struck for a decision about their words (BRIEF 4.5); only a child-safety escalation keeps its strike (5.5). */
    static boolean identitySurface(String surface) {
        return "identity".equals(TextMod.PROFILE_OF.get(surface));
    }

    /**
     * @param allowStrike false for a nightly name recheck: a word-list change must not punish somebody for a name they chose before (the review row is
     *                    still made; the decision keeps its value, a strike row is simply not written)
     */
    Verdict commit(Computed c, UUID userId, String entityType, String entityRef, boolean carries, boolean reported, boolean allowStrike) {
        TextMod.TextDecision d = c.decision();
        final String strikeValue = identitySurface(c.surface()) && !d.action().equals("escalate") ? "none" : d.strike();
        boolean shadow = c.mode().equals("shadow");
        boolean acting = !shadow;
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        boolean advisory = entityType == null;
        boolean effects = carries && acting && !advisory && userId != null;
        boolean chat = c.surface().equals("chat");
        boolean wantsReview = effects && ((d.review() && !chat) || reported);
        boolean wantsRescan = acting && !advisory && (d.rescan() || reported) && props.isRescanEnabled();

        boolean stored = true;
        try {
            DecisionStore.Row row = new DecisionStore.Row(id, now, shadow ? null : userId, c.surface(), c.lang(), d.action(), d.reasons(), c.scoreBucket(),
                    c.guardVerdict(), c.hits(), d.review() || wantsReview, d.appealable(), strikeValue, d.supportCard(), wantsRescan, c.modelVersion(), c.configVersion(), c.hash(),
                    shadow ? null : entityType, shadow ? null : entityRef, null, null, c.topCategory());
            atomic.run(() -> {
                decisions.insert(row);
                if (wantsReview) {
                    int priority = d.action().equals("escalate") ? 1 : (d.action().equals("limit") || !d.review()) ? 3 : 2;
                    // one item, one open review: a second look at the same item (a rescan, a report) only adds a row when it is MORE urgent
                    Optional<ReviewStore.Item> open = reviews.openForEntity(entityType, entityRef);
                    if (open.isEmpty() || open.get().priority() > priority) {
                        reviews.insert(id, priority, c.text(), now, now.plus(Math.max(1, Math.min(30, props.getReviewRetentionDays())), ChronoUnit.DAYS));
                    }
                }
                if (effects && allowStrike && !strikeValue.equals("none")) {
                    // one item, one live strike: a pending one is activated by a child-safety escalation, otherwise nothing is added
                    Optional<StrikeStore.Row> live = strikes.liveForEntity(entityType, entityRef);
                    Instant ends = now.plus(c.strikeDays(), ChronoUnit.DAYS);
                    if (live.isEmpty()) {
                        if (strikeValue.equals("now")) strikes.insertActive(userId, id, now, ends);
                        else strikes.insertPending(userId, id, now);
                    } else if (strikeValue.equals("now") && live.get().state().equals("pending")) {
                        strikes.activate(live.get().decisionId(), now, ends);
                    }
                }
            });
        } catch (RuntimeException e) {
            stored = false;
            metrics.count("persist.failed");
            log.error("[MODTEXT] decision not saved ({}); the action is not changed", e.getClass().getSimpleName());
        }
        metrics.decision(d.action(), c.lang(), c.surface(), c.mode());
        if (stored) {
            log.debug("[MODTEXT] decision {} surface={} lang={} action={} reasons={} bucket={} model={} config={}", id, c.surface(), c.lang(), d.action(),
                    d.reasons(), c.scoreBucket(), c.modelVersion(), c.configVersion());
            if (wantsRescan) {
                try {
                    rescan.request(entityType, entityRef, id);
                } catch (RuntimeException e) {
                    metrics.count("rescan.lost");
                }
            }
        }
        String hint = chat && d.action().equals("nudge") ? "mod.nudgeSent" : null;
        boolean showCard = d.supportCard() && props.isSupportCardEnabled();
        return new Verdict(d.action(), stored && !shadow ? id : null, d.messageKey(), d.appealable() && stored, showCard, d.review(), d.rescan(), acting,
                c.surface(), c.lang(), c.mode(), hint);
    }

    // ───────────── 3. the rescan lane and the name recheck ─────────────

    /** The worst acting decision of an item, computed again and NOT written (the rescan only writes when it raises the action). */
    public record Recheck(Computed computed, String fieldName) {
        public int rank() {
            return TextMod.ACTIONS.indexOf(computed.decision().action());
        }

        /** True when nothing is missing from this answer (a score came in), so the item needs no further rescan. */
        public boolean complete() {
            return !computed.decision().rescan();
        }
    }

    /**
     * Decides an item again for the rescan lane. Nothing is written. Empty when no surface of the item acts (off or shadow) or there was nothing to
     * read. The mode of each surface is the current one; staff status is read from the item's author.
     */
    public java.util.Optional<Recheck> recheck(ModerationSubmission sub, boolean reply) {
        try {
            if (!props.isEnabled() || sub == null || sub.empty()) return Optional.empty();
            UUID user = sub.authorId();
            boolean isStaff = user != null && staff.isStaff(user);
            Recheck best = null;
            for (ModerationTextField f : sub.textFields()) {
                String surface = TextSurfaces.of(sub.entityType(), f.name(), reply);
                if (surface == null) continue;
                String mode = config.effectiveMode(surface, user, isStaff);
                if (!acts(mode)) continue;
                TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(f.text());
                if (!p.ok()) continue;
                long budget = surface.equals("chat") ? props.getChatBudgetMs() : props.getPreflightBudgetMs();
                Computed c = compute(surface, p.value(), user, reply, mode, budget, true);
                Recheck r = new Recheck(c, f.name());
                if (best == null || r.rank() > best.rank()) best = r;
            }
            return Optional.ofNullable(best);
        } catch (RuntimeException e) {
            metrics.count("recheck.failed");
            return Optional.empty();
        }
    }

    /** Writes the raised decision of a rescan, with its review copy and strike. Returns the verdict (a rescan never publishes anything by itself). */
    public Verdict commitRecheck(Recheck r, UUID userId, String entityType, String entityRef) {
        Verdict v = commit(r.computed(), userId, entityType, entityRef, true);
        if (v.decisionId() != null) {
            try {
                decisions.markRaised(v.decisionId());               // only a decision that changed an existing item can be released by an appeal
            } catch (RuntimeException e) {
                metrics.count("persist.failed");
            }
        }
        return v;
    }

    /**
     * The nightly name check (BRIEF 7.7): is a name that was fine yesterday on the word list today? Only the word list is read. A hit makes a
     * decision and a review row for a person to look at; the name is NEVER changed here. Returns true when a new review was made.
     */
    public boolean recheckName(UUID userId, String surface, String name) {
        try {
            if (!props.isEnabled() || userId == null || name == null || name.isBlank()) return false;
            String mode = config.view().surface(surface).mode();
            if (!(mode.equals("enforce") || mode.equals("lexicon_only"))) return false;
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(name);
            if (!p.ok()) return false;
            Computed c = compute(surface, p.value(), userId, false, "lexicon_only", props.getPreflightBudgetMs(), true);
            int rank = TextMod.ACTIONS.indexOf(c.decision().action());
            if (rank < TextMod.ACTIONS.indexOf("hold")) return false;
            var last = decisions.latestForEntity("USER", userId + ":" + surface);
            if (last.isPresent() && java.util.Arrays.equals(last.get().textHash(), c.hash())) return false;      // the same name was already looked at
            Verdict v = commit(c, userId, "USER", userId + ":" + surface, true, false, false);
            return v.decisionId() != null;
        } catch (RuntimeException e) {
            metrics.count("recheck.failed");
            return false;
        }
    }

    /**
     * A recipient REPORTED an item (message, comment, post, bio...): decides the text once more with the current rules, keeps a text copy for the
     * reviewer (30 days at most, the only way chat text ever gets one) and asks the rescan lane to look again. Never throws; returns false when v2
     * is off for the surface or the text is not readable.
     */
    public boolean snapshotReported(UUID authorId, String entityType, String entityRef, String surface, String text) {
        try {
            if (!props.isEnabled() || authorId == null || entityType == null || entityRef == null || surface == null || text == null || text.isBlank()) return false;
            if (!TextSurfaces.known(surface)) return false;
            String mode = config.effectiveMode(surface, authorId, staff.isStaff(authorId));
            if (!acts(mode)) return false;
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(text);
            if (!p.ok()) return false;
            Computed c = compute(surface, p.value(), authorId, surface.equals("reply"), mode,
                    surface.equals("chat") ? props.getChatBudgetMs() : props.getPreflightBudgetMs(), true);
            Verdict v = commit(c, authorId, entityType, entityRef, true, true);
            return v.decisionId() != null;
        } catch (RuntimeException e) {
            metrics.count("report.snapshot_failed");
            return false;
        }
    }

    /**
     * Decides one field of something that is not a content item, with the same writes as an item (decision, review copy, strike): a display name, a
     * bio, a tag. Empty when the surface is off for this person (nothing changes) or the text has nothing to read. Never throws.
     */
    public java.util.Optional<Verdict> decideField(UUID userId, String entityType, String entityRef, String surface, String text) {
        try {
            if (!props.isEnabled() || userId == null || surface == null || text == null || text.isBlank() || !TextSurfaces.known(surface)) return Optional.empty();
            String mode = config.effectiveMode(surface, userId, staff.isStaff(userId));
            if (mode.equals("off")) return Optional.empty();
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(text);
            if (!p.ok()) return Optional.empty();
            Computed c = compute(surface, p.value(), userId, false, mode, props.getPreflightBudgetMs(), true);
            Verdict v = commit(c, userId, entityType, entityRef, true);
            return Optional.of(new Verdict(v.action(), v.decisionId(), v.messageKey(), v.appealable(), v.supportCard(), v.review(), v.rescan(), v.acting(),
                    v.surface(), v.lang(), c.mode(), v.hint()));
        } catch (RuntimeException e) {
            metrics.count("field.failed");
            log.warn("[MODTEXT] a field check failed ({}); nothing changes", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * A name typed by someone who has no account yet (sign-up, legacy register). Decides with the word list only (no model), writes one decision row
     * with no person on it (nothing to strike, nothing to appeal), and answers the decision. Empty when the surface is off, or the sign-up is not in the
     * surface's rollout (a person with no account has no bucket: only a surface at 100 percent reaches them). Never throws.
     */
    public java.util.Optional<Verdict> decideAnonymousName(String entityType, String entityRef, String surface, String text) {
        try {
            if (!props.isEnabled() || surface == null || text == null || text.isBlank() || !TextSurfaces.known(surface)) return Optional.empty();
            String mode = config.effectiveMode(surface, null, false);
            if (!acts(mode)) return Optional.empty();
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(text);
            if (!p.ok()) return Optional.empty();
            Computed c = compute(surface, p.value(), null, false, "lexicon_only", props.getPreflightBudgetMs(), true);
            Verdict v = commit(c, null, entityType, entityRef, false);
            return Optional.of(new Verdict(v.action(), v.decisionId(), v.messageKey(), false, false, v.review(), v.rescan(), v.acting(),
                    v.surface(), v.lang(), c.mode(), v.hint()));
        } catch (RuntimeException e) {
            metrics.count("field.failed");
            return Optional.empty();
        }
    }

    /**
     * May this hashtag stay on an item? Word list only (a tag is a few letters; no model call). A hit of any strength drops the tag (the item itself
     * is unchanged) and leaves a decision row on the item with no text, so the lexicon owners can count them. Mode off: always true. Never throws.
     *
     * @param authorId the item's author, for the surface's rollout bucket; may be null (the rollout then does not reach the tag, as for any unknown person)
     */
    public boolean tagAllowed(UUID authorId, String entityType, String entityRef, String tag) {
        try {
            if (!props.isEnabled() || tag == null || tag.isBlank()) return true;
            String mode = config.effectiveMode("tag", authorId, authorId != null && staff.isStaff(authorId));
            if (!acts(mode)) return true;
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(tag);
            if (!p.ok()) return true;
            Computed c = compute("tag", p.value(), authorId, false, "lexicon_only", props.getPreflightBudgetMs(), true);
            if (TextMod.ACTIONS.indexOf(c.decision().action()) < TextMod.ACTIONS.indexOf("limit")) return true;
            commit(c, null, entityType, entityRef, false);
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * What the rules say about this text, with NOTHING written (no decision, no copy, no log of the text): used for search queries, which are
     * never stored. Empty when the surface is off or the mode does not act.
     */
    public java.util.Optional<String> peekAction(UUID userId, String surface, String text) {
        try {
            if (!props.isEnabled() || text == null || text.isBlank() || !TextSurfaces.known(surface)) return Optional.empty();
            String mode = config.effectiveMode(surface, userId, userId != null && staff.isStaff(userId));
            if (!acts(mode)) return Optional.empty();
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(text);
            if (!p.ok()) return Optional.empty();
            Computed c = compute(surface, p.value(), userId, false, mode.equals("enforce") ? "lexicon_only" : mode, props.getPreflightBudgetMs(), false);
            return Optional.of(c.decision().action());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Links the decisions of a submission to its moderation case (after the case row exists). Never throws. */
    public void attachCase(List<UUID> decisionIds, UUID caseId) {
        if (caseId == null || decisionIds == null) return;
        for (UUID id : decisionIds) {
            try {
                decisions.attachCase(id, caseId);
            } catch (RuntimeException e) {
                metrics.count("attach.failed");
            }
        }
    }
}

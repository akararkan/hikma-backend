package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.moderation.text.store.AppealStore;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The author's own decisions and their appeals (BRIEF 5.7, 6.3). One appeal per decision (a unique key), a note of at most 500 characters, answered
 * by a DIFFERENT person than the first reviewer (enforced here, not only in the screen). An overturn cancels the strike; a HELD item is published
 * through {@code decideManually}; a BLOCKED text was never saved, so the author is told it is allowed and posts it again (PHASE0 X5).
 */
@Slf4j
@Service
public class TextAppealService {

    public static final int NOTE_MAX = 500, WINDOW_DAYS = 30;

    public record Decision(String decisionId, String surface, String action, Instant createdAt, boolean appealable, String appealStatus) {
    }

    public record DecisionPage(List<Decision> items, String nextCursor) {
    }

    public record Answer(long appealId, String status, String answerKey) {
    }

    /** One open appeal for the reviewer; the text only when a review copy still exists and it is not child safety. */
    public record OpenAppeal(String appealId, String decisionId, String surface, String lang, Instant createdAt, String originalAction, String note, String text,
                             boolean noPreview, boolean firstReviewerIsMe) {
    }

    public record OpenAppeals(List<OpenAppeal> items, String nextCursor) {
    }

    private final AppealStore appeals;
    private final DecisionStore decisions;
    private final ReviewStore reviews;
    private final TextStrikeService strikes;
    private final CaseDecider decider;
    private final TextNotices notices;
    private final TextModMetrics metrics;
    private final Clock clock;

    @Autowired
    public TextAppealService(AppealStore appeals, DecisionStore decisions, ReviewStore reviews, TextStrikeService strikes, CaseDecider decider, TextNotices notices,
                             TextModMetrics metrics) {
        this(appeals, decisions, reviews, strikes, decider, notices, metrics, Clock.systemUTC());
    }

    public TextAppealService(AppealStore appeals, DecisionStore decisions, ReviewStore reviews, TextStrikeService strikes, CaseDecider decider, TextNotices notices,
                             TextModMetrics metrics, Clock clock) {
        this.appeals = appeals;
        this.decisions = decisions;
        this.reviews = reviews;
        this.strikes = strikes;
        this.decider = decider;
        this.notices = notices;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Text moderation v2, wave B: undoes a limit or a late hold on the item itself. Optional. */
    @Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.job.TextItemRelease release;

    void setRelease(ak.dev.nibras.app.moderation.text.job.TextItemRelease r) {
        this.release = r;
    }

    /** Review fixes: the answer and the strike change in one transaction (optional, so a test can build the service without it). */
    @Autowired(required = false)
    private Atomic atomic;

    void setAtomic(Atomic a) {
        this.atomic = a;
    }

    private void atomic(Runnable work) {
        if (atomic == null) work.run();
        else atomic.run(work);
    }

    // ───────────── the author ─────────────

    /** The last 30 days of this person's decisions that matter to them (limit, hold, block), no text. Escalations show as blocks and are not appealable. */
    public DecisionPage myDecisions(UUID userId, int limit, String cursor) {
        int n = Math.max(1, Math.min(50, limit));
        Instant before = parseCursor(cursor);
        Instant since = clock.instant().minus(WINDOW_DAYS, ChronoUnit.DAYS);
        List<DecisionStore.Row> rows = decisions.listForUser(userId, since, before, n + 1);
        boolean more = rows.size() > n;
        List<DecisionStore.Row> page = more ? rows.subList(0, n) : rows;
        List<Decision> out = new ArrayList<>();
        for (DecisionStore.Row r : page) {
            String status = appeals.findByDecision(r.id()).map(AppealStore.Row::status).orElse(null);
            out.add(new Decision(r.id().toString(), r.surface(), r.action().equals("escalate") ? "block" : r.action(), r.createdAt(), r.appealable(), status));
        }
        String next = more ? String.valueOf(page.get(page.size() - 1).createdAt().toEpochMilli()) : null;
        return new DecisionPage(out, next);
    }

    private Instant parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return clock.instant().plusSeconds(1);
        try {
            return Instant.ofEpochMilli(Long.parseLong(cursor));
        } catch (NumberFormatException e) {
            return clock.instant().plusSeconds(1);
        }
    }

    /**
     * @throws AppException 404 when the decision is not theirs, not a real item, too old or not appealable; 409 when it already has an appeal; 400 for a long note
     */
    public long create(UUID userId, UUID decisionId, String note) {
        String clean = note == null ? null : note.trim();
        if (clean != null && clean.isEmpty()) clean = null;
        if (clean != null && clean.codePointCount(0, clean.length()) > NOTE_MAX) throw TextReviewService.bad("INVALID_NOTE", "The note is too long.");
        DecisionStore.Row d = decisions.find(decisionId).orElse(null);
        if (d == null || d.userId() == null || !d.userId().equals(userId) || !d.appealable() || d.entityType() == null
                || d.createdAt().isBefore(clock.instant().minus(WINDOW_DAYS, ChronoUnit.DAYS))) {
            throw TextReviewService.notFound();
        }
        Optional<Long> id = appeals.insert(decisionId, userId, clean, clock.instant());
        if (id.isEmpty()) throw new AppException("There is already an appeal for this.", HttpStatus.CONFLICT, "APPEAL_EXISTS");
        metrics.count("appeals.created");
        return id.get();
    }

    /** Only the author sees an appeal's answer; anybody else gets 404. */
    public Answer answer(UUID userId, long appealId) {
        AppealStore.Row a = appeals.find(appealId).filter(x -> x.userId().equals(userId)).orElseThrow(TextReviewService::notFound);
        String key = switch (a.status()) {
            case "overturned" -> "mod.appealOverturned";
            case "upheld" -> "mod.appealUpheld";
            default -> null;
        };
        return new Answer(a.id(), a.status(), key);
    }

    // ───────────── the reviewer ─────────────

    public OpenAppeals open(TextAccess access, UUID me, String cursor, String lang, int limit) {
        int n = Math.max(1, Math.min(TextReviewService.PAGE_MAX, limit));
        long after = 0;
        try {
            if (cursor != null && !cursor.isBlank()) after = Long.parseLong(cursor);
        } catch (NumberFormatException ignored) {
            after = 0;
        }
        List<OpenAppeal> out = new ArrayList<>();
        long last = after;
        boolean more = false;
        // The language filter is applied here (the lists are small and the languages are few): read on until a page is full or the list ends.
        while (out.size() < n) {
            List<AppealStore.Item> rows = appeals.listOpen(last, 100);
            if (rows.isEmpty()) break;
            for (AppealStore.Item it : rows) {
                last = it.appeal().id();
                if (!access.review() || !access.sees(it.lang()) || (lang != null && !lang.equals(it.lang()))) continue;
                if (out.size() == n) {
                    more = true;
                    break;
                }
                ReviewStore.Item rev = reviews.findByDecision(it.appeal().decisionId()).orElse(null);
                boolean p1 = rev != null && rev.priority() == 1;
                String text = null;
                if (rev != null && !p1) text = reviews.find(rev.id(), true).map(ReviewStore.Item::text).orElse(null);
                out.add(new OpenAppeal(String.valueOf(it.appeal().id()), it.appeal().decisionId().toString(), it.surface(), it.lang(), it.appeal().createdAt(),
                        TextReviewService.wire(it.originalAction()), it.appeal().note(), text, p1 || text == null, it.firstReviewer() != null && it.firstReviewer().equals(me)));
            }
            if (more) break;
            if (rows.size() < 100) break;
        }
        String next = more && !out.isEmpty() ? out.get(out.size() - 1).appealId() : null;
        return new OpenAppeals(out, next);
    }

    /** @param result upheld or overturned */
    public void resolve(long appealId, String result, String note, UUID reviewer, TextAccess access) {
        if (!Set.of("upheld", "overturned").contains(result)) throw TextReviewService.bad("INVALID_RESULT", "Unknown result");
        if (note != null && note.codePointCount(0, note.length()) > NOTE_MAX) throw TextReviewService.bad("INVALID_NOTE", "The note is too long.");
        if (!access.review()) throw TextReviewService.forbidden();
        AppealStore.Row a = appeals.find(appealId).orElseThrow(TextReviewService::notFound);
        DecisionStore.Row d = decisions.find(a.decisionId()).orElseThrow(TextReviewService::notFound);
        if (!access.sees(d.lang())) throw TextReviewService.forbidden();
        if (reviewer != null && reviewer.equals(a.userId())) throw new AppException("You can't answer your own appeal.", HttpStatus.CONFLICT, "OWN_ITEM");
        ReviewStore.Item first = reviews.findByDecision(a.decisionId()).orElse(null);
        if (first != null && first.priority() == 1 && !access.childSafety()) throw TextReviewService.forbidden();
        if (first != null && first.reviewer() != null && first.reviewer().equals(reviewer)) {
            throw new AppException("An appeal must be read by a different reviewer than the first decision.", HttpStatus.CONFLICT, "SAME_REVIEWER");
        }
        boolean overturned = result.equals("overturned");
        // the answer, the strike and the review that is still open about the same decision are ONE unit: an appeal that overturned a hold must not
        // leave an open review behind that another reviewer could uphold, hiding the item again
        atomic(() -> {
            if (!appeals.resolve(appealId, result, reviewer, clock.instant())) {
                throw new AppException("This appeal was already answered.", HttpStatus.CONFLICT, "ALREADY_RESOLVED");
            }
            if (overturned) {
                strikes.overturned(a.decisionId());
                if (first != null && ("open".equals(first.status()) || "escalated".equals(first.status()))) reviews.resolve(first.id(), "overturned", reviewer, clock.instant());
            } else {
                strikes.upheld(a.decisionId());
            }
        });
        metrics.count(overturned ? "appeals.overturned" : "appeals.upheld");
        if (overturned) {
            if (d.action().equals("hold") && d.caseId() != null) {
                try {
                    decider.decide(d.caseId(), true, "text appeal overturned", reviewer);       // publishes through the applier
                } catch (RuntimeException e) {
                    metrics.count("review.apply_failed");
                    log.error("[MODTEXT] a held item could not be published ({}); the moderation sweeper will retry", e.getClass().getSimpleName());
                }
            }
            // a LIMIT or a late hold (no case) is lifted on the item itself; a BLOCK was never saved: only the strike is cancelled and the author is
            // told to post it again (X5)
            if (release != null) {
                try {
                    release.release(d);
                } catch (RuntimeException e) {
                    metrics.count("review.apply_failed");
                }
            }
        }
        notices.appealAnswered(a.userId(), overturned);
    }
}

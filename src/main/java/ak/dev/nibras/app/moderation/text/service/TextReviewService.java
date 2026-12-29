package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The human queue (BRIEF 6.5): the texts that need a person, the languages they speak, priority 1 (child safety) only for the child-safety
 * allow-list. A reviewer UPHOLDS (the machine was right: a pending strike becomes active, a HELD item is removed through the existing appliers),
 * OVERTURNS (the strike is cancelled, a HELD item is published through {@code decideManually}; a BLOCKED text was never saved, so the author is only
 * told it is allowed and posts it again, PHASE0 X5), or ESCALATES. Nothing here ever returns a score, a word, or the reason.
 */
@Slf4j
@Service
public class TextReviewService {

    public static final int NOTE_MAX = 500, PAGE_MAX = 50;

    /** One card of the queue. {@code text} is null for priority 1 ({@code noPreview}). */
    public record QueueItem(String id, int priority, String lang, String surface, String action, Instant createdAt, String text, boolean noPreview,
                            Integer scoreBucket, String category, String guardVerdict, boolean legalHold) {
    }

    public record QueuePage(List<QueueItem> items, String nextCursor) {
    }

    private final ReviewStore reviews;
    private final DecisionStore decisions;
    private final TextStrikeService strikes;
    private final CaseDecider decider;
    private final TextNotices notices;
    private final TextModMetrics metrics;
    private final Clock clock;

    @Autowired
    public TextReviewService(ReviewStore reviews, DecisionStore decisions, TextStrikeService strikes, CaseDecider decider, TextNotices notices, TextModMetrics metrics) {
        this(reviews, decisions, strikes, decider, notices, metrics, Clock.systemUTC());
    }

    public TextReviewService(ReviewStore reviews, DecisionStore decisions, TextStrikeService strikes, CaseDecider decider, TextNotices notices, TextModMetrics metrics,
                             Clock clock) {
        this.reviews = reviews;
        this.decisions = decisions;
        this.strikes = strikes;
        this.decider = decider;
        this.notices = notices;
        this.metrics = metrics;
        this.clock = clock;
    }

    public static AppException notFound() {
        return new AppException("Not found", HttpStatus.NOT_FOUND, "TEXTMOD_NOT_FOUND");
    }

    public static AppException forbidden() {
        return new AppException("You are not on the list for this.", HttpStatus.FORBIDDEN, "TEXTMOD_FORBIDDEN");
    }

    public static AppException bad(String code, String message) {
        return new AppException(message, HttpStatus.BAD_REQUEST, code);
    }

    public QueuePage queue(TextAccess access, String lang, Integer priority, String cursor, int limit) {
        Set<Integer> prios = new HashSet<>(access.priorities());
        if (priority != null) prios.retainAll(Set.of(priority));
        Set<String> langs = access.langs() == null ? (lang == null ? null : Set.of(lang)) : new HashSet<>(access.langs());
        if (access.langs() != null && lang != null) langs.retainAll(Set.of(lang));
        int n = Math.max(1, Math.min(PAGE_MAX, limit));
        List<ReviewStore.Item> rows = reviews.openQueue(langs, prios, ReviewStore.Cursor.decode(cursor), n + 1);
        boolean more = rows.size() > n;
        List<ReviewStore.Item> page = more ? rows.subList(0, n) : rows;
        List<QueueItem> out = new ArrayList<>();
        for (ReviewStore.Item r : page) {
            boolean noPreview = r.priority() == 1;
            out.add(new QueueItem(String.valueOf(r.id()), r.priority(), r.lang(), r.surface(), wire(r.action()), r.createdAt(), noPreview ? null : r.text(), noPreview,
                    r.scoreBucket(), r.topCategory(), r.guardVerdict(), r.legalHold()));
        }
        String next = more ? new ReviewStore.Cursor(page.get(page.size() - 1).priority(), page.get(page.size() - 1).id()).encode() : null;
        return new QueuePage(out, next);
    }

    /** The reviewer sees the machine's action as the apps do: an escalation is a block. */
    static String wire(String action) {
        return "escalate".equals(action) ? "block" : action;
    }

    /** @param result upheld, overturned or escalated */
    public void resolve(long reviewId, String result, String note, UUID reviewer, TextAccess access) {
        if (!Set.of("upheld", "overturned", "escalated").contains(result)) throw bad("INVALID_RESULT", "Unknown result");
        if (note != null && note.codePointCount(0, note.length()) > NOTE_MAX) throw bad("INVALID_NOTE", "The note is too long.");
        ReviewStore.Item item = reviews.find(reviewId, false).orElseThrow(TextReviewService::notFound);
        if (!access.canOpen(item.priority(), item.lang())) throw forbidden();
        // nobody judges their own text (a staff member's own held item can land in the queue they are allowed to answer)
        if (reviewer != null && reviewer.equals(item.userId())) throw new AppException("You can't answer a review about your own text.", HttpStatus.CONFLICT, "OWN_ITEM");
        if ("escalated".equals(item.status())) {
            // an escalated item waits, at priority 1, for a child-safety reviewer who is not the person who escalated it, and it gets a final answer
            if (result.equals("escalated")) throw bad("INVALID_RESULT", "It was already escalated.");
            if (!access.childSafety()) throw forbidden();
            if (reviewer != null && reviewer.equals(item.reviewer())) {
                throw new AppException("An escalated item must be answered by a different reviewer.", HttpStatus.CONFLICT, "SAME_REVIEWER");
            }
        }
        // the answer and the strike are ONE unit: a failure of the strike change leaves the item open, so a retry works
        atomic(() -> {
            if (!reviews.resolve(reviewId, result, reviewer, clock.instant())) {
                throw new AppException("This item was already answered.", HttpStatus.CONFLICT, "ALREADY_RESOLVED");
            }
            switch (result) {
                case "upheld" -> strikes.upheld(item.decisionId());
                case "overturned" -> strikes.overturned(item.decisionId());
                default -> {
                    // escalated: it stays on the strike as it is, and in the queue (priority 1) until a child-safety reviewer decides
                }
            }
        });
        metrics.count("review.resolved", "result", result);
        // what happens to the item itself comes after the answer is safe; a failure there is logged and the moderation sweeper retries
        switch (result) {
            case "upheld" -> {
                if (item.action().equals("hold")) hideHeld(item);
            }
            case "overturned" -> {
                if (item.action().equals("hold")) publishHeld(item, reviewer);
                releaseItem(item);
                if (item.userId() != null && !item.action().equals("limit")) notices.reviewOverturned(item.userId());
            }
            default -> {
            }
        }
    }

    /** Text moderation v2, review fixes: the answer and the strike change in one transaction (optional, so a test can build the service without it). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Atomic atomic;

    void setAtomic(Atomic a) {
        this.atomic = a;
    }

    private void atomic(Runnable work) {
        if (atomic == null) work.run();
        else atomic.run(work);
    }

    /** Text moderation v2, wave B: undoes a limit or a late hold on the item itself. Optional, so a test can build the service without it. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.job.TextItemRelease release;

    void setRelease(ak.dev.nibras.app.moderation.text.job.TextItemRelease r) {
        this.release = r;
    }

    private void releaseItem(ReviewStore.Item item) {
        if (release == null) return;
        try {
            decisions.find(item.decisionId()).ifPresent(release::release);
        } catch (RuntimeException e) {
            metrics.count("review.apply_failed");
        }
    }

    private void publishHeld(ReviewStore.Item item, UUID reviewer) {
        runCase(item, true, reviewer, "text review overturned");
    }

    private void hideHeld(ReviewStore.Item item) {
        runCase(item, false, null, "text review upheld");
    }

    private void runCase(ReviewStore.Item item, boolean approve, UUID reviewer, String reason) {
        if (item.caseId() == null) return;
        try {
            decider.decide(item.caseId(), approve, reason, reviewer);
        } catch (RuntimeException e) {
            metrics.count("review.apply_failed");
            log.error("[MODTEXT] a held item could not be {} ({}); the moderation sweeper will retry", approve ? "published" : "hidden", e.getClass().getSimpleName());
        }
    }

    /** Child-safety allow-list only: keep the text copy past 30 days when the lawyer says a report must be kept. */
    public void legalHold(long reviewId, boolean hold, TextAccess access) {
        if (!access.childSafety()) throw forbidden();
        reviews.find(reviewId, false).orElseThrow(TextReviewService::notFound);
        reviews.setLegalHold(reviewId, hold);
    }

    /** The decision of a review (for the audit line): the id, never the text. */
    public UUID decisionOf(long reviewId) {
        return reviews.find(reviewId, false).map(ReviewStore.Item::decisionId).orElse(null);
    }
}

package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateRepository;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Records watch history into {@code activity_views_by_user} / {@code activity_view_state}
 * (docs/activity/ACTIVITY_API.md, "POST /events", and brief section 11).
 *
 * <p>Two inputs: the client's batched view events, and the existing Reels viewer call
 * ({@code POST /api/v1/posts/{postId}/reels/view}), teed here so the viewer needs no change. Nothing is recorded while
 * history is paused, for the user's own content, or (events) for content the user cannot see.</p>
 *
 * <p><b>Upsert rules.</b> A view within 30 minutes of the item's last view adds {@code watch_ms} but not
 * {@code view_count}; a later one adds both and moves the row to its new time. An event older than the last view (a late
 * delivery) adds its watch time and never moves {@code last_viewed_at} back. Writes go new time row, then state, then
 * the old time row's delete, so a crash leaves at worst a superseded row that the reader skips. One instance serialises
 * upserts per item; two instances racing on the same item at the same moment can lose one event's watch time.</p>
 */
@Slf4j
@Service
public class ActivityViewRecorder {

    static final Duration NEW_VIEW_GAP = Duration.ofMinutes(30);
    static final Duration MAX_AHEAD    = Duration.ofMinutes(5);
    static final Duration MAX_AGE      = Duration.ofHours(24);
    static final int      MAX_EVENTS   = 50;
    static final long     MAX_WATCH_MS = Duration.ofHours(6).toMillis();
    static final long     MAX_DURATION_MS = Duration.ofHours(24).toMillis();

    private final ActivityViewByUserRepository times;
    private final ActivityViewStateRepository  states;
    private final ActivitySettingsService      settings;
    private final ActivityRedisState           redisState;
    private final ActivityContentResolver      resolver;
    private final PostByIdRepository           posts;
    private final ReentrantLock[] locks = new ReentrantLock[256];
    Clock clock = Clock.systemUTC();

    public ActivityViewRecorder(ActivityViewByUserRepository times, ActivityViewStateRepository states,
                                ActivitySettingsService settings, ActivityRedisState redisState,
                                ActivityContentResolver resolver, PostByIdRepository posts) {
        this.times = times;
        this.states = states;
        this.settings = settings;
        this.redisState = redisState;
        this.resolver = resolver;
        this.posts = posts;
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
    }

    record Parsed(UUID eventId, UUID contentId, long watchMs, Long durationMs, boolean completed, Instant at) {}

    // ── POST /events ─────────────────────────────────────────────────────

    /** @return how many events were recorded (the rest were duplicates, invalid, unavailable or own content). */
    public int recordEvents(UUID userId, List<ActivityDtos.Event> events) {
        if (events == null || events.isEmpty()) return 0;
        if (events.size() > MAX_EVENTS) throw ActivityErrors.invalidRange("At most 50 events per request.");
        if (settings.isHistoryPaused(userId)) return 0;                     // accepted, nothing stored

        Instant now = clock.instant();
        Map<UUID, Parsed> batch = new LinkedHashMap<>();
        for (ActivityDtos.Event e : events) {
            Parsed p = parse(e, now);
            if (p != null) batch.putIfAbsent(p.eventId(), p);               // one event id once, also inside a batch
        }
        if (batch.isEmpty()) return 0;

        Set<UUID> contentIds = new LinkedHashSet<>();
        for (Parsed p : batch.values()) contentIds.add(p.contentId());
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(userId, contentIds);

        List<Parsed> ordered = new ArrayList<>(batch.values());
        ordered.sort(Comparator.comparing(Parsed::at));                       // offline buffers arrive oldest first
        int recorded = 0, skipped = 0;
        for (Parsed p : ordered) {
            ActivityContentResolver.Resolved r = resolved.get(p.contentId());
            if (r == null || !r.available()) { skipped++; continue; }       // content the user cannot see
            UUID author = authorOf(r);
            if (author == null || author.equals(userId)) { skipped++; continue; }   // own content (decision 11)
            if (!redisState.claimEvent(userId, p.eventId())) { skipped++; continue; }
            try {
                upsert(userId, r.content().kind(), p.contentId(), p.watchMs(), p.durationMs(), p.completed(), p.at());
                recorded++;
            } catch (RuntimeException ex) {
                redisState.releaseEvent(userId, p.eventId());
                log.warn("[ACTIVITY] view event {} for {} not stored: {}", p.eventId(), p.contentId(),
                        ex.getClass().getSimpleName());
            }
        }
        log.debug("[ACTIVITY] events user={} received={} recorded={} skipped={}", userId, events.size(), recorded, skipped);
        return recorded;
    }

    private static UUID authorOf(ActivityContentResolver.Resolved r) {
        if (r.post() != null && r.post().getAuthorId() != null) return r.post().getAuthorId();
        if (r.content() != null && r.content().author() != null) {
            try { return UUID.fromString(r.content().author().id()); } catch (RuntimeException ignored) { return null; }
        }
        return null;
    }

    Parsed parse(ActivityDtos.Event e, Instant now) {
        if (e == null) return null;
        UUID eventId = uuid(e.eventId());
        UUID contentId = uuid(e.contentId());
        if (eventId == null || contentId == null) return null;
        String type = e.contentType() == null ? "" : e.contentType().trim().toLowerCase(Locale.ROOT);
        if (!type.equals("post") && !type.equals("reel")) return null;
        long watch = clamp(e.watchMs() == null ? 0L : e.watchMs(), 0L, MAX_WATCH_MS);
        Long duration = e.durationMs() == null || e.durationMs() < 0 ? null : Math.min(e.durationMs(), MAX_DURATION_MS);
        return new Parsed(eventId, contentId, watch, duration, Boolean.TRUE.equals(e.completed()),
                clampAt(parseAt(e.at()), now));
    }

    /** {@code at} no more than 5 minutes ahead and no more than 24 hours old; a missing or bad time reads as now. */
    static Instant clampAt(Instant at, Instant now) {
        Instant t = at == null ? now : at;
        Instant hi = now.plus(MAX_AHEAD), lo = now.minus(MAX_AGE);
        if (t.isAfter(hi)) t = hi;
        if (t.isBefore(lo)) t = lo;
        return t.truncatedTo(ChronoUnit.MILLIS);
    }

    private static Instant parseAt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return Instant.parse(raw.trim()); }
        catch (DateTimeParseException e) {
            try { return OffsetDateTime.parse(raw.trim()).toInstant(); }
            catch (DateTimeParseException e2) { return null; }
        }
    }

    private static UUID uuid(String s) {
        if (s == null) return null;
        try { return UUID.fromString(s.trim()); } catch (IllegalArgumentException e) { return null; }
    }

    private static long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }

    // ── the Reels viewer tee ─────────────────────────────────────────────

    /**
     * Called by {@code ReelViewServiceImpl.recordWatch}. Best-effort: a failure here never fails the watch call.
     * Skipped while paused and for the viewer's own reel.
     */
    public void recordReelWatch(UUID userId, UUID postId, Integer watchedSeconds) {
        if (userId == null || postId == null) return;
        try {
            if (settings.isHistoryPaused(userId)) return;
            PostByIdEntity p = posts.findById(postId).orElse(null);
            if (p == null || p.getAuthorId() == null || userId.equals(p.getAuthorId())) return;
            long ms = watchedSeconds == null ? 0L : clamp(watchedSeconds * 1000L, 0L, MAX_WATCH_MS);
            upsert(userId, "reel", postId, ms, null, false, clock.instant());
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY] reel watch tee skipped for user={} post={}: {}", userId, postId,
                    e.getClass().getSimpleName());
        }
    }

    // ── the upsert ───────────────────────────────────────────────────────

    void upsert(UUID userId, String type, UUID contentId, long watchMs, Long durationMs, boolean completed, Instant at) {
        Instant t = at.truncatedTo(ChronoUnit.MILLIS);
        ReentrantLock lock = locks[Math.floorMod(Objects.hash(userId, type, contentId), locks.length)];
        lock.lock();
        try {
            ActivityViewStateEntity s = states.find(userId, type, contentId).orElse(null);
            if (s == null) {
                ActivityViewStateEntity n = ActivityViewStateEntity.builder()
                        .userId(userId).contentType(type).contentId(contentId)
                        .lastViewedAt(t).viewCount(1).watchMs(watchMs).durationMs(durationMs)
                        .completed(completed).firstViewedAt(t).build();
                times.save(timeRow(n));
                states.save(n);
                return;
            }
            long watch = (s.getWatchMs() == null ? 0L : s.getWatchMs()) + watchMs;
            Long duration = durationMs != null ? durationMs : s.getDurationMs();
            boolean done = Boolean.TRUE.equals(s.getCompleted()) || completed;
            Instant first = s.getFirstViewedAt() == null || t.isBefore(s.getFirstViewedAt()) ? t : s.getFirstViewedAt();
            Instant last = s.getLastViewedAt();
            int count = s.getViewCount() == null ? 1 : s.getViewCount();

            if (last != null && !t.isAfter(last)) {
                // Late (or same-millisecond) event: totals only, the row stays where it is.
                ActivityViewStateEntity n = s.toBuilder().watchMs(watch).durationMs(duration)
                        .completed(done).firstViewedAt(first).build();
                times.save(timeRow(n));
                states.save(n);
                return;
            }
            boolean newView = last == null || !t.isBefore(last.plus(NEW_VIEW_GAP));
            ActivityViewStateEntity n = s.toBuilder().lastViewedAt(t).viewCount(newView ? count + 1 : count)
                    .watchMs(watch).durationMs(duration).completed(done).firstViewedAt(first).build();
            times.save(timeRow(n));                                       // the new position first,
            states.save(n);                                               // then the state points at it,
            if (last != null) times.deleteRow(userId, last, type, contentId);   // then the old position goes
        } finally {
            lock.unlock();
        }
    }

    static ActivityViewByUserEntity timeRow(ActivityViewStateEntity s) {
        return ActivityViewByUserEntity.builder()
                .userId(s.getUserId()).lastViewedAt(s.getLastViewedAt())
                .contentType(s.getContentType()).contentId(s.getContentId())
                .viewCount(s.getViewCount()).watchMs(s.getWatchMs()).durationMs(s.getDurationMs())
                .completed(s.getCompleted()).firstViewedAt(s.getFirstViewedAt())
                .build();
    }
}

package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SessionInterest;
import ak.dev.nibras.app.feed.core.SessionInterest.Signal;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Reels event ingestion (spec §14.11) — step 7/8 of the pipeline: log events asynchronously, update the session
 * interest vector in real time.
 *
 * <p><b>Intake</b> ({@link #accept}) validates and bounds a batch (≤ {@value #MAX_BATCH} events, only for the Reel in
 * the URL, only known event types), stamps the authenticated viewer and an integrity verdict, publishes each event to
 * {@code feed.reels.view.events} and returns immediately (202). If the broker is down the event is processed inline
 * instead — an interaction is never lost to an outage.</p>
 *
 * <p><b>Processing</b> ({@link #process}) is idempotent per {@code event_id}: {@code reel_view_end} through the
 * primary key of {@code reel_views}; every other event through a Redis once-only marker. What an event means is always
 * derived on the server ({@link ReelEventRules}); technical stalls and autoplay-without-attention never teach the
 * feed, and a single fast skip is only a gentle nudge (acceptance #21).</p>
 */
@Slf4j
@Service
public class ReelEventService {

    public static final int MAX_BATCH = 50;
    public static final String ROUTING_PREFIX = "reels.view.";
    static final Set<String> TYPES = Set.of("reel_impression", "reel_view_start", "reel_view_progress", "reel_loop",
            "reel_view_end", "reel_stall", "reel_interaction", "reel_feedback");

    private final FeedProperties props;
    private final ReelStore store;
    private final ReelCatalog catalog;
    private final ReelSessionStore sessions;
    private final ReelTestPoolService pools;
    private final TopicScoreStore topics;
    private final FeedPreferenceStore prefs;
    private final AuthorAffinityService affinity;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    /** Optional: a qualified Reel view also counts toward the video pipeline's AV1-promotion threshold. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.media.video.VideoViewRelay videoViews;

    public ReelEventService(FeedProperties props, ReelStore store, ReelCatalog catalog, ReelSessionStore sessions,
                            ReelTestPoolService pools, TopicScoreStore topics, FeedPreferenceStore prefs,
                            AuthorAffinityService affinity, RabbitTemplate rabbit, ObjectMapper mapper,
                            StringRedisTemplate redis, MeterRegistry meters) {
        this.props = props; this.store = store; this.catalog = catalog; this.sessions = sessions; this.pools = pools;
        this.topics = topics; this.prefs = prefs; this.affinity = affinity; this.rabbit = rabbit; this.mapper = mapper;
        this.redis = redis; this.meters = meters;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Intake
    // ═════════════════════════════════════════════════════════════════════════

    /** Validate, stamp and enqueue. Never throws for a malformed event — it is counted as ignored. */
    public EventsAck accept(UUID userId, UUID pathReelId, List<ReelEvent> events) {
        if (events == null || events.isEmpty()) return new EventsAck(0, 0, 0);
        int accepted = 0, ignored = 0;
        List<ReelEvent> take = events.size() > MAX_BATCH ? events.subList(0, MAX_BATCH) : events;
        ignored += events.size() - take.size();

        boolean trusted = trusted(userId, take.size());
        Instant now = Instant.now();
        for (ReelEvent e : take) {
            if (!valid(e, pathReelId)) { ignored++; continue; }
            QueuedEvent q = new QueuedEvent(userId, e, trusted, now, 1);
            if (!publish(q)) {
                try { process(q); } catch (Exception ex) { log.debug("[REELS-EVENT] inline processing failed: {}", ex.getMessage()); ignored++; continue; }
            }
            accepted++;
        }
        meters.counter("feed.reels.events.accepted").increment(accepted);
        return new EventsAck(accepted, ignored, 0);
    }

    static boolean valid(ReelEvent e, UUID pathReelId) {
        if (e == null || e.eventId() == null || e.eventId().isBlank() || e.eventId().length() > 64) return false;
        if (e.type() == null || !TYPES.contains(e.type().trim().toLowerCase(Locale.ROOT))) return false;
        return e.reelId() != null && e.reelId().equals(pathReelId);       // events for a different Reel are ignored
    }

    private boolean trusted(UUID userId, int batchSize) {
        long rate = 0;
        try {
            String k = "reels:evrate:" + userId + ":" + (System.currentTimeMillis() / 60_000);
            Long n = redis.opsForValue().increment(k, batchSize);
            if (n != null && n == batchSize) redis.expire(k, Duration.ofMinutes(2));
            rate = n == null ? 0 : n;
        } catch (Exception ignored) { /* fail open */ }
        Instant created = null;
        try { created = store.accountCreatedAt(userId); } catch (Exception ignored) { /* fail open */ }
        return IntegrityCheck.trusted(created, rate, Instant.now());
    }

    private boolean publish(QueuedEvent q) {
        try {
            byte[] body = mapper.writeValueAsBytes(q);
            Message m = MessageBuilder.withBody(body).setContentType("application/json")
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build();
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, ROUTING_PREFIX + q.event().type().toLowerCase(Locale.ROOT), m);
            return true;
        } catch (Exception e) {
            log.debug("[REELS-EVENT] broker unavailable, processing inline: {}", e.getMessage());
            return false;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Processing (queue consumer + inline fallback)
    // ═════════════════════════════════════════════════════════════════════════

    /** @return false when the event was a replay of one already processed */
    public boolean process(QueuedEvent q) {
        ReelEvent e = q.event();
        String type = e.type().trim().toLowerCase(Locale.ROOT);
        String session = e.sessionId() == null || e.sessionId().isBlank() ? "default" : e.sessionId();
        return switch (type) {
            case "reel_view_end" -> viewEnd(q, session);
            case "reel_loop" -> once(e) && loop(q, session);
            case "reel_interaction" -> once(e) && interaction(q, session);
            case "reel_feedback" -> once(e) && feedback(q, session);
            case "reel_stall" -> { meters.counter("feed.reels.stall").increment(); yield true; }   // quality-of-experience only
            default -> true;       // impression / start / progress: accepted, nothing to learn (no attention proof)
        };
    }

    /** Redis once-only marker for events that have no row of their own. */
    private boolean once(ReelEvent e) {
        try {
            Boolean first = redis.opsForValue().setIfAbsent("reels:ev:" + e.eventId(), "1", Duration.ofDays(1));
            return first == null || first;
        } catch (Exception ex) {
            return true;
        }
    }

    private boolean viewEnd(QueuedEvent q, String session) {
        ReelEvent e = q.event();
        UUID user = q.userId();
        ReelMeta meta = catalog.load(List.of(e.reelId())).get(e.reelId());
        FeedProperties.Reels cfg = props.getReels();

        int watch = clamp(e.watchMs(), 0, 6 * 3_600_000);
        int clientDur = clamp(e.durationMs(), 0, 3 * 3_600_000);
        int duration = meta != null && meta.durationKnown() ? (int) meta.durationMs() : clientDur;   // never trust the client's length when we know it
        boolean burst = store.quickExitsSince(user, cfg.getFastSkipMs(), 15) >= 4;
        ReelEventRules.Derived d = ReelEventRules.derive(watch, duration, e.loopCount() == null ? 0 : e.loopCount(), burst, cfg);

        boolean isNew = store.insertView(new ReelStore.ViewRow(e.eventId(), user, e.reelId(),
                meta == null ? null : meta.creatorId(), session, e.feedRequestId(), watch, duration, d.loops(),
                e.exitReason(), e.muted(), d.qualifiedView(), d.fastSkip(), d.completed(), e.at()));
        if (!isNew) return false;
        meters.counter("feed.reels.views", "fastSkip", String.valueOf(d.fastSkip())).increment();
        if (d.qualifiedView() && videoViews != null) {
            try { videoViews.onPostViewed(e.reelId(), user); } catch (Exception ex) { /* the counter must never fail a Reel event */ }
        }
        if (meta == null) return true;

        Signal signal = ReelEventRules.signalOf(d);
        learn(user, session, meta, signal, d);

        // test-pool counters (integrity-filtered)
        var pool = store.pool(e.reelId());
        if (pool.isPresent()) {
            boolean rateAbuse = false;
            if (!IntegrityCheck.discard(q.trusted(), rateAbuse, pool.get().stage())) {
                store.bump(e.reelId(), new ReelStore.Delta(d.qualifiedStart() ? 1 : 0, d.qualifiedView() ? 1 : 0,
                        d.completed() ? 1 : 0, 0, 0, 0, 0, 0, d.fastSkip() ? 1 : 0));
            }
        }
        return true;
    }

    private void learn(UUID user, String session, ReelMeta meta, Signal signal, ReelEventRules.Derived d) {
        if (signal == null) return;                                // autoplay without attention: nothing is learned
        applySession(user, session, meta.topicId(), signal);
        char outcome = signal == Signal.REPLAY ? 'R' : signal == Signal.COMPLETE ? 'C' : signal == Signal.FAST_SKIP ? 'S' : 'P';
        sessions.pushOutcome(user, session, outcome);
        sessions.incr(user, session, "views");
        if (d.completed()) sessions.incr(user, session, "completions");

        if (meta.topicId() != null) {
            switch (signal) {
                case COMPLETE -> topics.bump(user, meta.topicId(), 0.4, 0.6);
                case REPLAY -> topics.bump(user, meta.topicId(), 0.6, 0.8);
                case WATCH_PARTIAL -> topics.bump(user, meta.topicId(), 0.1, 0.15);
                default -> { /* a single fast skip changes no stored interest (acceptance #21) */ }
            }
        }
        if ((signal == Signal.COMPLETE || signal == Signal.REPLAY) && meta.creatorId() != null) {
            affinity.record(user, meta.creatorId(), AuthorAffinityService.WEIGHT_WATCH);
        }
    }

    private boolean loop(QueuedEvent q, String session) {
        ReelMeta meta = catalog.load(List.of(q.event().reelId())).get(q.event().reelId());
        if (meta == null) return true;
        applySession(q.userId(), session, meta.topicId(), Signal.REPLAY);
        return true;
    }

    private boolean interaction(QueuedEvent q, String session) {
        ReelEvent e = q.event();
        Signal s = ReelEventRules.interactionSignal(e.interaction());
        if (s == null) return true;                                // caption / sound toggles teach nothing
        ReelMeta meta = catalog.load(List.of(e.reelId())).get(e.reelId());
        if (meta == null) return true;
        applySession(q.userId(), session, meta.topicId(), s);
        if (s == Signal.FOLLOW && meta.topicId() != null) topics.bump(q.userId(), meta.topicId(), 0.8, 0.5);
        // like / comment / share / save already teach the feed through their own endpoints (FeedSignals); here we only
        // feed the Reel's own promotion counters.
        store.pool(e.reelId()).ifPresent(p -> {
            if (!IntegrityCheck.discard(q.trusted(), false, p.stage())) {
                store.bump(e.reelId(), new ReelStore.Delta(0, 0, 0, s == Signal.SHARE ? 1 : 0, s == Signal.SAVE ? 1 : 0,
                        s == Signal.FOLLOW ? 1 : 0, 0, 0, 0));
            }
        });
        return true;
    }

    private boolean feedback(QueuedEvent q, String session) {
        ReelEvent e = q.event();
        String kind = e.feedback() == null ? "" : e.feedback().trim().toLowerCase(Locale.ROOT);
        ReelMeta meta = catalog.load(List.of(e.reelId())).get(e.reelId());
        Integer topic = meta == null ? null : meta.topicId();
        UUID creator = meta == null ? null : meta.creatorId();
        UUID user = q.userId();
        String reason = e.reason() == null ? null : (e.reason().length() > 24 ? e.reason().substring(0, 24) : e.reason());

        switch (kind) {
            case "hide" -> {
                prefs.addFeedback(feedback(user, e.reelId(), creator, topic, "HIDE", "POST", reason));
                negative(user, session, topic, Signal.HIDE, -1.0, -1.5);
                store.pool(e.reelId()).ifPresent(p -> store.bump(e.reelId(), new ReelStore.Delta(0, 0, 0, 0, 0, 0, 1, 0, 0)));
            }
            case "not_interested" -> {
                prefs.addFeedback(feedback(user, e.reelId(), creator, topic, "NOT_INTERESTED", "POST", reason));
                negative(user, session, topic, Signal.NOT_INTERESTED, -1.5, -2.0);
                store.pool(e.reelId()).ifPresent(p -> store.bump(e.reelId(), new ReelStore.Delta(0, 0, 0, 0, 0, 0, 1, 0, 0)));
            }
            case "show_fewer" -> {
                prefs.addFeedback(feedback(user, e.reelId(), creator, topic, "SHOW_FEWER", topic != null ? "TOPIC" : "AUTHOR", reason));
                negative(user, session, topic, Signal.NOT_INTERESTED, -0.8, -1.2);
            }
            case "report" -> {
                prefs.addFeedback(feedback(user, e.reelId(), creator, topic, "REPORT", "POST", reason));
                store.pool(e.reelId()).ifPresent(p -> {
                    store.bump(e.reelId(), new ReelStore.Delta(0, 0, 0, 0, 0, 0, 0, 1, 0));
                    pools.evaluateNow(e.reelId());                       // a rising report rate holds the Reel at once (§14.6)
                });
            }
            default -> { return true; }
        }
        return true;
    }

    private static FeedPreferenceStore.Feedback feedback(UUID user, UUID reel, UUID creator, Integer topic,
                                                         String kind, String scope, String reason) {
        return new FeedPreferenceStore.Feedback(null, user, reel, creator, topic, kind, scope, reason, "REELS", Instant.now());
    }

    private void negative(UUID user, String session, Integer topic, Signal s, double longDelta, double shortDelta) {
        applySession(user, session, topic, s);
        if (topic != null) topics.bump(user, topic, longDelta, shortDelta);
    }

    /** Step 8 — the session embedding moves after every Reel. */
    private void applySession(UUID user, String session, Integer topic, Signal signal) {
        Map<Integer, Double> v = sessions.interest(user, session);
        sessions.saveInterest(user, session, SessionInterest.update(v, topic, signal,
                props.getReels().getSessionEmaAlpha(), 1.0));
        if (ReelEventRules.strong(signal)) sessions.incr(user, session, "strong");
    }

    private static int clamp(Integer v, int lo, int hi) { return v == null ? lo : Math.max(lo, Math.min(hi, v)); }
}

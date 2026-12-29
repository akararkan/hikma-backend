package ak.dev.nibras.app.guest.project;

import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Every 5 minutes: projects the best public reels of the last 30 days into the guest read-model and writes the reels ORDER
 * ({@code guest_reel_rank}) per language ({@code ckb ar kmr en}) plus {@code all}. The score is the existing reel popularity formula
 * (not personalised): {@code (reactions*3 + comments*2 + views + 1) * exp(-ageHours/48)}. The rank is only an order; the guest
 * views decide visibility on every request, so a reel hidden after a run disappears from the next page without waiting for the next run.
 * It also projects the most popular posts (for the guest Home list) and re-checks projected rows (visible ones are re-read and hidden
 * when no longer visible; hidden ones of authors who are visible again are restored).
 *
 * <p>A Redis lock ({@code guest:rank:lock}) keeps two instances from running it together.</p>
 */
@Slf4j
@Component
public class GuestReelRankJob {

    public static final String LOCK_KEY = "guest:rank:lock";
    static final List<String> LANGUAGES = List.of("ckb", "ar", "kmr", "en");

    private final NamedParameterJdbcTemplate jdbc;
    private final PostCounterRepository counters;
    private final GuestProjector projector;
    private final GuestProjectionStore store;
    private final StringRedisTemplate redis;
    private final GuestProperties props;
    private final int perList;
    private final int candidateCap;
    private final int recheckVisible;
    private final int recheckHidden;

    public GuestReelRankJob(NamedParameterJdbcTemplate jdbc, PostCounterRepository counters, GuestProjector projector, GuestProjectionStore store,
                            StringRedisTemplate redis, GuestProperties props,
                            @Value("${nibras.guest.rank.per-list:300}") int perList,
                            @Value("${nibras.guest.rank.candidate-cap:4000}") int candidateCap,
                            @Value("${nibras.guest.rank.recheck-visible:300}") int recheckVisible,
                            @Value("${nibras.guest.rank.recheck-hidden:100}") int recheckHidden) {
        this.jdbc = jdbc; this.counters = counters; this.projector = projector; this.store = store; this.redis = redis; this.props = props;
        this.perList = perList; this.candidateCap = candidateCap; this.recheckVisible = recheckVisible; this.recheckHidden = recheckHidden;
    }

    @Scheduled(fixedDelayString = "${nibras.guest.rank.interval-ms:300000}", initialDelayString = "${nibras.guest.rank.initial-delay-ms:60000}")
    public void scheduled() {
        if (!props.isEnabled()) return;
        runOnce();
    }

    /** The manual trigger (tests, an admin tool). Returns the number of reels ranked in the {@code all} list, or -1 when another run holds the lock. */
    public int runOnce() {
        String token = UUID.randomUUID().toString();
        boolean locked;
        try {
            locked = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK_KEY, token, Duration.ofMinutes(4)));
        } catch (Exception e) {
            log.warn("[GUEST] rank job skipped: the lock store is not reachable");
            return -1;
        }
        if (!locked) return -1;
        try {
            return run();
        } catch (Exception e) {
            log.warn("[GUEST] rank job failed: {}", e.getClass().getSimpleName());
            return -1;
        } finally {
            try {
                if (token.equals(redis.opsForValue().get(LOCK_KEY))) redis.delete(LOCK_KEY);
            } catch (Exception ignored) { /* the lock expires by itself */ }
        }
    }

    private record Doc(UUID id, String language, Instant publishedAt) { }

    private int run() {
        long t0 = System.currentTimeMillis();
        int rechecked = recheck();

        List<Doc> reels = candidates("REEL");
        Map<UUID, Double> reelScore = scores(reels);
        Set<UUID> toProject = new LinkedHashSet<>();
        Map<String, List<UUID>> order = new LinkedHashMap<>();
        for (String lang : LANGUAGES) order.put(lang, top(reels, reelScore, lang));
        order.put("all", top(reels, reelScore, null));
        order.values().forEach(toProject::addAll);

        List<Doc> postDocs = candidates("POST");
        Map<UUID, Double> postScore = scores(postDocs);
        List<UUID> topPosts = postDocs.stream().sorted(Comparator.comparingDouble((Doc d) -> -postScore.getOrDefault(d.id(), 0.0))).limit(perList).map(Doc::id).toList();
        toProject.addAll(topPosts);

        Set<UUID> visible = new LinkedHashSet<>();
        for (UUID id : toProject) {
            if (projector.project(id) == GuestProjector.Result.VISIBLE) visible.add(id);
        }
        int allCount = 0;
        for (Map.Entry<String, List<UUID>> e : order.entrySet()) {
            List<GuestProjectionStore.Ranked> ranked = new ArrayList<>();
            for (UUID id : e.getValue()) if (visible.contains(id)) ranked.add(new GuestProjectionStore.Ranked(id, reelScore.getOrDefault(id, 0.0)));
            store.replaceRank(e.getKey(), ranked);
            if (e.getKey().equals("all")) allCount = ranked.size();
        }
        int pruned = store.pruneOld();
        log.info("[GUEST] rank job: reels={} posts={} projected={} visible={} rechecked={} pruned={} in {} ms", reels.size(), postDocs.size(), toProject.size(),
                visible.size(), rechecked, pruned, System.currentTimeMillis() - t0);
        return allCount;
    }

    private int recheck() {
        int n = 0;
        for (UUID id : store.recheckBatch(recheckVisible, recheckHidden)) {
            projector.project(id);
            n++;
        }
        return n;
    }

    /** Public, approved documents of the last 30 days, newest first (capped). */
    private List<Doc> candidates(String contentType) {
        return jdbc.query("""
                SELECT content_id, language, published_at FROM search_documents
                 WHERE content_type = :t AND visibility = 'PUBLIC' AND moderation_state = 'APPROVED' AND published_at > now() - interval '30 days'
                 ORDER BY published_at DESC LIMIT :cap
                """, new MapSqlParameterSource().addValue("t", contentType).addValue("cap", candidateCap),
                (rs, i) -> new Doc(rs.getObject("content_id", UUID.class), rs.getString("language"), rs.getTimestamp("published_at").toInstant()));
    }

    /** (reactions*3 + comments*2 + views + 1) * exp(-ageHours/48), counters read in bulk. */
    private Map<UUID, Double> scores(List<Doc> docs) {
        Map<UUID, PostCounterEntity> byId = new HashMap<>();
        for (int i = 0; i < docs.size(); i += 100) {
            List<UUID> chunk = docs.subList(i, Math.min(docs.size(), i + 100)).stream().map(Doc::id).toList();
            try {
                counters.findAllByPostIdIn(chunk).forEach(c -> byId.put(c.getPostId(), c));
            } catch (Exception e) {
                log.debug("[GUEST] counter chunk failed: {}", e.getClass().getSimpleName());
            }
        }
        Instant now = Instant.now();
        Map<UUID, Double> out = new HashMap<>();
        for (Doc d : docs) out.put(d.id(), score(byId.get(d.id()), d.publishedAt(), now));
        return out;
    }

    static double score(PostCounterEntity c, Instant publishedAt, Instant now) {
        long reactions = c != null && c.getReactionCount() != null ? c.getReactionCount() : 0L;
        long comments = c != null && c.getCommentCount() != null ? c.getCommentCount() : 0L;
        long views = c != null && c.getViewCount() != null ? c.getViewCount() : 0L;
        double ageHours = (now.toEpochMilli() - publishedAt.toEpochMilli()) / 3_600_000.0;
        return (reactions * 3.0 + comments * 2.0 + views + 1.0) * Math.exp(-ageHours / 48.0);
    }

    private List<UUID> top(List<Doc> docs, Map<UUID, Double> score, String language) {
        return docs.stream().filter(d -> language == null || language.equals(d.language()))
                .sorted(Comparator.comparingDouble((Doc d) -> -score.getOrDefault(d.id(), 0.0)).thenComparing(d -> d.id().toString()))
                .limit(perList).map(Doc::id).toList();
    }
}

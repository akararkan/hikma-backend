package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.core.CommentPolicy;
import ak.dev.nibras.app.feed.core.LanguageDetector;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Featured-comment selection for a card (spec §5). Takes the newest comments of a post, applies the §5.1 eligibility
 * rules, scores them with {@link CommentPolicy#quality}, and picks per §5.2: up to two friends' comments, else the
 * author's pinned/reply, else the best community comment above the quality floor, else nothing.
 */
@Slf4j
@Service
public class FeaturedCommentService {

    private static final int SCAN = 24;

    private final CommentByPostRepository comments;
    private final CommentCounterRepository counters;
    private final ProfileLookup profiles;

    public FeaturedCommentService(CommentByPostRepository comments, CommentCounterRepository counters, ProfileLookup profiles) {
        this.comments = comments; this.counters = counters; this.profiles = profiles;
    }

    /** One card to select for: its post, the post's author, and the friends who acted on it. */
    public record Request(UUID postId, UUID postAuthor, Map<UUID, Actor> socialActors) { }

    /** Dedicated pool for the per-post Cassandra reads (nothing waits on it from inside, so it cannot starve). */
    private static final java.util.concurrent.ExecutorService READS = java.util.concurrent.Executors.newFixedThreadPool(
            8, new java.util.concurrent.ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "featured-reads-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * @param socialActors friends that did the comment/reply actions on this post (from the story decision), keyed by user
     * @param postAuthor   the post's author — their comments are "author replies" (§5.2.2)
     * @param viewerLang   the viewer's preferred language, for the language-match term
     */
    public List<FeaturedComment> select(UUID viewer, ViewerFilter filter, UUID postId, UUID postAuthor,
                                        Map<UUID, Actor> socialActors, String viewerLang) {
        return selectAll(viewer, filter, List.of(new Request(postId, postAuthor, socialActors)), viewerLang)
                .getOrDefault(postId, List.of());
    }

    /**
     * The same selection for a whole page of cards: the comment partitions are read in parallel (Cassandra, one per
     * post) but the commenters' profiles and the comment counters are fetched ONCE for the page instead of once per
     * post (perf: 2 statements per page instead of 2 per card). Per-card results are identical to {@link #select}.
     */
    public Map<UUID, List<FeaturedComment>> selectAll(UUID viewer, ViewerFilter filter, List<Request> reqs, String viewerLang) {
        if (reqs == null || reqs.isEmpty()) return Map.of();
        Map<UUID, java.util.concurrent.CompletableFuture<List<CommentByPostEntity>>> reads = new LinkedHashMap<>();
        for (Request r : reqs) {
            UUID postId = r.postId();
            reads.put(postId, java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return comments.newestPage(postId, SCAN); }
                catch (Exception e) { log.debug("[FEATURED] comments unavailable for {}: {}", postId, e.getMessage()); return List.<CommentByPostEntity>of(); }
            }, READS));
        }
        Map<UUID, List<CommentByPostEntity>> rowsOf = new HashMap<>();
        Set<UUID> authorIds = new HashSet<>();
        List<UUID> commentIds = new ArrayList<>();
        reads.forEach((postId, f) -> {
            List<CommentByPostEntity> rows = f.join();
            rowsOf.put(postId, rows);
            for (CommentByPostEntity r : rows) {
                if (r.getAuthorId() != null) authorIds.add(r.getAuthorId());
                commentIds.add(r.getCommentId());
            }
        });
        if (commentIds.isEmpty()) return Map.of();
        Map<UUID, Profile> profile = profiles.bulk(authorIds);

        Map<UUID, CommentCounterEntity> counts = new HashMap<>();
        try {
            for (CommentCounterEntity c : counters.findAllById(commentIds)) counts.put(c.getCommentId(), c);
        } catch (Exception ignored) { /* counts are an enrichment */ }

        Map<UUID, List<FeaturedComment>> out = new HashMap<>();
        for (Request req : reqs) {
            List<CommentByPostEntity> rows = rowsOf.getOrDefault(req.postId(), List.of());
            if (rows.isEmpty()) continue;
            out.put(req.postId(), pick(viewer, filter, req.postAuthor(),
                    req.socialActors() == null ? Map.of() : req.socialActors(), viewerLang, rows, profile, counts));
        }
        return out;
    }

    private List<FeaturedComment> pick(UUID viewer, ViewerFilter filter, UUID postAuthor, Map<UUID, Actor> socialActors,
                                       String viewerLang, List<CommentByPostEntity> rows, Map<UUID, Profile> profile,
                                       Map<UUID, CommentCounterEntity> counts) {
        List<CommentCandidate> pool = new ArrayList<>();
        for (CommentByPostEntity r : rows) {
            if (!eligible(r, viewer, filter, profile.get(r.getAuthorId()))) continue;
            String text = r.getTextContent();
            if (text == null || text.isBlank()) continue;
            CommentCounterEntity cc = counts.get(r.getCommentId());
            int likes = cc == null || cc.getReactionCount() == null ? 0 : (int) Math.max(0, cc.getReactionCount());
            int replies = cc == null || cc.getReplyCount() == null ? 0 : (int) Math.max(0, cc.getReplyCount());
            boolean langMatch = viewerLang != null && viewerLang.equalsIgnoreCase(
                    LanguageDetector.detect(text).language() == null ? "" : LanguageDetector.detect(text).language());
            boolean byAuthor = postAuthor != null && postAuthor.equals(r.getAuthorId());
            double spam = QualityRisk.estimate(text);
            double q = CommentPolicy.quality(new CommentSignals(text.length(), replies, likes, byAuthor, langMatch, spam, 0));
            pool.add(new CommentCandidate(r.getCommentId(), r.getAuthorId(), text, r.getCreatedAt(), likes, replies, q,
                    langMatch, false, byAuthor, socialActors.get(r.getAuthorId())));
        }
        return CommentPolicy.select(pool, viewer);
    }

    /** §5.1: not deleted / hidden / rejected / pending, and the commenter is visible to the viewer. */
    private boolean eligible(CommentByPostEntity r, UUID viewer, ViewerFilter f, Profile author) {
        if (Boolean.TRUE.equals(r.getDeleted())) return false;
        String st = r.getModerationStatus();
        if (st != null && !st.isBlank() && !"APPROVED".equalsIgnoreCase(st)) return false;
        UUID a = r.getAuthorId();
        if (a == null || a.equals(viewer)) return false;
        if (f.blocked().contains(a) || f.muted().contains(a)) return false;
        return author != null && author.active();
    }
}

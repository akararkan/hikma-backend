package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.api.FeedDtos.FeedPage;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.FeedComposer.SessionState;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.store.*;
import ak.dev.nibras.app.knowledge.topics.TopicFollowStore;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.FeedTimelineService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.cassandra.service.PostTopicIndex;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.search.service.PostDiscoveryService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * For You through the real pipeline with fake stores: it is never empty, the newest public posts hold a fixed share of the page, and
 * what the viewer may not see is never one of them. Following reads the timeline read-through and nothing else.
 */
class ForYouLatestTest {

    final UUID viewer = UUID.randomUUID();
    final Instant t0 = Instant.now().minusSeconds(3600);
    final Map<UUID, PostByIdEntity> canonical = new HashMap<>();
    final List<UUID> latestRows = new ArrayList<>();
    final Set<UUID> seen = new HashSet<>();
    final Set<UUID> notEligible = new HashSet<>();
    final Map<String, SessionState> stored = new HashMap<>();
    /** What the fake followed timeline holds (fan-out rows and rows read through), newest first. */
    final List<FeedByUserEntity> followedRows = new ArrayList<>();

    FeedTimelineService timeline = mock(FeedTimelineService.class);
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    FeedSessionService sessions = mock(FeedSessionService.class);
    FeedPipeline pipeline;
    ThreadPoolTaskExecutor executor;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void wire() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4); executor.setMaxPoolSize(4); executor.initialize();
        FeedProperties props = new FeedProperties();
        PostHydrator hydrator = mock(PostHydrator.class);
        when(hydrator.hydrateHomeFeed(any())).thenAnswer(i -> ((List<FeedByUserEntity>) i.getArgument(0)).stream()
                .filter(r -> canonical.containsKey(r.getPostId())).map(r -> item(r.getPostId())).toList());
        when(hydrator.hydrateByIds(anyList())).thenAnswer(i -> ((List<UUID>) i.getArgument(0)).stream()
                .filter(canonical::containsKey).map(this::item).toList());
        PostByIdRepository postRepo = mock(PostByIdRepository.class);
        when(postRepo.findAllById(any())).thenAnswer(i -> {
            List<PostByIdEntity> out = new ArrayList<>();
            for (UUID id : (Iterable<UUID>) i.getArgument(0)) if (canonical.containsKey(id)) out.add(canonical.get(id));
            return out;
        });
        EligibilityService eligibility = mock(EligibilityService.class);
        ViewerFilter filter = new ViewerFilter(viewer, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        when(eligibility.filterForRequest(viewer)).thenReturn(filter);
        when(eligibility.eligiblePosts(any(), anyList(), any(), any())).thenAnswer(i -> ((List<EligibilityService.PostFacts>) i.getArgument(1)).stream()
                .filter(f -> f.visibility() == null || "PUBLIC".equalsIgnoreCase(f.visibility())).map(EligibilityService.PostFacts::postId).filter(id -> !notEligible.contains(id)).collect(Collectors.toSet()));
        RelationshipService relationships = mock(RelationshipService.class);
        when(relationships.graphOf(viewer)).thenReturn(new Graph(viewer, Set.of(), Set.of()));
        SocialContextService social = mock(SocialContextService.class);
        when(social.assemble(any(), any(), anyList(), any())).thenReturn(Map.of());
        when(sessions.load(any(), any())).thenAnswer(i -> stored.computeIfAbsent(String.valueOf((Object) i.getArgument(1)), k -> new SessionState()).copy());
        doAnswer(i -> { stored.put(String.valueOf((Object) i.getArgument(1)), ((SessionState) i.getArgument(2)).copy()); return null; })
                .when(sessions).save(any(), any(), any());
        when(sessions.seenAt(any(), anyCollection())).thenAnswer(i -> {
            Map<UUID, Instant> m = new HashMap<>();
            for (UUID id : (Collection<UUID>) i.getArgument(1)) if (seen.contains(id)) m.put(id, Instant.now());
            return m;
        });
        ObjectProvider<ReelsCarouselProvider> reels = mock(ObjectProvider.class);
        FeaturedCommentService featured = mock(FeaturedCommentService.class);
        pipeline = new FeedPipeline(props, timeline, hydrator, postRepo, mock(PostTopicIndex.class), mock(PostDiscoveryService.class),
                mock(TopicFollowStore.class), mock(TopicScoreStore.class), mock(AuthorAffinityService.class), eligibility, relationships,
                social, mock(SocialActivityStore.class), featured, sessions, mock(FeedLogStore.class), mock(ProfileLookup.class), jdbc,
                executor, new SimpleMeterRegistry(), reels, mock(ReactionTypeStore.class));
        when(timeline.followingTimeline(any(), any(), any(), anyInt())).thenAnswer(i -> {
            Instant before = i.getArgument(2);
            int n = i.getArgument(3);
            return followedRows.stream().filter(r -> before == null || r.getCreatedAt().isBefore(before))
                    .sorted(Comparator.comparing(FeedByUserEntity::getCreatedAt).reversed()).limit(n).toList();
        });
        when(jdbc.queryForList(contains("search_documents"), any(SqlParameterSource.class), eq(UUID.class))).thenAnswer(i -> new ArrayList<>(latestRows));
    }

    private FeedItemResponse item(UUID id) {
        PostByIdEntity p = canonical.get(id);
        return new FeedItemResponse(id, p.getAuthorId(), null, "POST", "TEXT", "words", null, null, 0, 0, 0, 0, 0, false, false, p.getCreatedAt());
    }

    private UUID latest(int minutesAgo, String visibility) {
        UUID id = UUID.randomUUID();
        canonical.put(id, PostByIdEntity.builder().id(id).authorId(UUID.randomUUID()).postType("TEXT").status("PUBLISHED")
                .visibility(visibility).createdAt(Instant.now().minusSeconds(minutesAgo * 60L)).build());
        latestRows.add(id);
        return id;
    }

    private FeedPage forYou(int limit) {
        return pipeline.run(new FeedPipeline.Request(viewer, FeedPipeline.Surface.FOR_YOU, null, limit, null, false, null, null));
    }

    @Test
    void forYouShowsTheNewestPublicPostsWhenNothingElseHasAnything() {
        UUID a = latest(5, "PUBLIC"), b = latest(1, "PUBLIC"), c = latest(30, "PUBLIC");
        FeedPage page = forYou(20);
        assertThat(page.items()).extracting(s -> s.post() == null ? null : s.post().id()).contains(a.toString(), b.toString(), c.toString());
    }

    @Test
    void whatIsNotPublicOrNotEligibleIsNeverAFreshSlot() {
        UUID ok = latest(2, "PUBLIC"), onlyMe = latest(1, "ONLY_ME"), followers = latest(1, "FOLLOWERS"), blocked = latest(1, "PUBLIC");
        notEligible.add(blocked);
        FeedPage page = forYou(20);
        List<String> ids = page.items().stream().map(s -> s.post() == null ? null : s.post().id()).toList();
        assertThat(ids).contains(ok.toString()).doesNotContain(onlyMe.toString(), followers.toString(), blocked.toString());
    }

    @Test
    void aFixedShareOfThePageIsTheNewestWhateverTheirScore() {
        List<UUID> posts = new ArrayList<>();
        for (int i = 1; i <= 12; i++) posts.add(latest(i, "PUBLIC"));
        FeedPage page = forYou(8);
        List<String> ids = page.items().stream().map(s -> s.post() == null ? null : s.post().id()).filter(Objects::nonNull).toList();
        // ceil(8 x 0.25) = 2 slots: the two newest posts are always on the page
        assertThat(ids).contains(posts.get(0).toString(), posts.get(1).toString());
        assertThat(ids.size()).isLessThanOrEqualTo(8);
    }

    @Test
    void anEmptyForYouComesBackWithWhatTheViewerAlreadySaw() {
        UUID a = latest(3, "PUBLIC"), b = latest(4, "PUBLIC");
        seen.add(a); seen.add(b);
        FeedPage page = forYou(20);
        assertThat(page.items()).as("never empty").isNotEmpty();
    }

    @Test
    void followingReadsTheTimelineReadThroughAndNotTheLatestPool() {
        latest(1, "PUBLIC");
        FeedPage page = pipeline.run(new FeedPipeline.Request(viewer, FeedPipeline.Surface.FOLLOWING, null, 20, null, false, null, null));
        verify(timeline).followingTimeline(eq(viewer), any(), isNull(), eq(20));
        verify(jdbc, never()).queryForList(contains("search_documents"), any(SqlParameterSource.class), eq(UUID.class));
        assertThat(page.items()).isEmpty();
    }

    // ── paging: a page stays full, nothing repeats, the feed ends cleanly ───────────────────────────────────────────────

    private FeedByUserEntity followedRow(UUID id, Instant at, UUID author) {
        return FeedByUserEntity.builder().userId(viewer).createdAt(at).postId(id).authorId(author).postType("TEXT").entityType("POST").build();
    }

    private UUID realFollowed(int minutesAgo) {
        UUID id = UUID.randomUUID();
        UUID author = UUID.randomUUID();
        Instant at = Instant.now().minusSeconds(minutesAgo * 60L);
        canonical.put(id, PostByIdEntity.builder().id(id).authorId(author).postType("TEXT").status("PUBLISHED").visibility("PUBLIC").createdAt(at).build());
        followedRows.add(followedRow(id, at, author));
        return id;
    }

    /** A row whose post is gone (deleted, hidden): it hydrates to nothing and costs a slot of the window. */
    private void staleFollowed(int minutesAgo) {
        followedRows.add(followedRow(UUID.randomUUID(), Instant.now().minusSeconds(minutesAgo * 60L), UUID.randomUUID()));
    }

    private FeedPage page(FeedPipeline.Surface surface, int limit, String cursor, String session) {
        return pipeline.run(new FeedPipeline.Request(viewer, surface, cursor, limit, session, false, null, null));
    }

    private static List<String> cardIds(FeedPage p) {
        return p.items().stream().filter(s -> s.post() != null).map(s -> s.post().id()).toList();
    }

    @Test
    void aFirstFollowingPageIsNeverEmptyBecauseTheNewestRowsAreGone() {
        for (int i = 1; i <= 30; i++) staleFollowed(i);                          // the newest 30 rows are posts that no longer exist
        List<UUID> real = new ArrayList<>();
        for (int i = 31; i <= 60; i++) real.add(realFollowed(i));
        FeedPage first = page(FeedPipeline.Surface.FOLLOWING, 20, null, "s1");
        assertThat(cardIds(first)).as("the page scans past the gone rows").hasSize(20);
        assertThat(cardIds(first)).containsExactlyElementsOf(real.subList(0, 20).stream().map(UUID::toString).toList());
        assertThat(first.nextCursor()).isNotNull();
    }

    @Test
    void followingPagesEveryPostOnceNewestFirstAndEndsWithNoCursor() {
        for (int i = 1; i <= 25; i++) staleFollowed(i);
        List<UUID> real = new ArrayList<>();
        for (int i = 26; i <= 70; i++) real.add(realFollowed(i));
        for (int i = 71; i <= 90; i++) staleFollowed(i);
        List<String> seenIds = new ArrayList<>();
        String cursor = null;
        FeedPage last = null;
        for (int n = 0; n < 12; n++) {
            last = page(FeedPipeline.Surface.FOLLOWING, 20, cursor, "s2");
            seenIds.addAll(cardIds(last));
            if (last.nextCursor() == null) break;
            if (last.items().isEmpty()) assertThat(last.nextCursor()).as("an empty page only carries a cursor while rows remain").isNotNull();
            cursor = last.nextCursor();
        }
        assertThat(seenIds).doesNotHaveDuplicates();
        assertThat(seenIds).containsExactlyElementsOf(real.stream().map(UUID::toString).toList());
        assertThat(last.nextCursor()).isNull();
        assertThat(last.allCaughtUp() || !last.items().isEmpty()).isTrue();
    }

    @Test
    void anEmptyFollowingFeedEndsAtOnceWithNoCursor() {
        FeedPage p = page(FeedPipeline.Surface.FOLLOWING, 20, null, "s3");
        assertThat(p.items()).isEmpty();
        assertThat(p.nextCursor()).isNull();
        assertThat(p.allCaughtUp()).isTrue();
    }

    @Test
    void forYouPagedInOneSessionNeverRepeatsAPostKeepsItsSizeAndEnds() {
        // the latest pool ignores the cursor on purpose (the worst case): the session alone must stop the repeats
        for (int i = 1; i <= 45; i++) latest(i, "PUBLIC");
        List<String> all = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String cursor = null, session = null;
        FeedPage p = null;
        for (int n = 0; n < 10; n++) {
            p = page(FeedPipeline.Surface.FOR_YOU, 20, cursor, session);
            session = p.feedSessionId();
            List<String> ids = cardIds(p);
            all.addAll(ids);
            sizes.add(ids.size());
            if (p.nextCursor() == null) break;
            cursor = p.nextCursor();
        }
        assertThat(all).as("no post twice in one session").doesNotHaveDuplicates();
        assertThat(all).hasSize(45);                                                // everything there is was delivered
        assertThat(sizes.subList(0, 2)).as("full pages while there is plenty").allMatch(sz -> sz >= 15);
        assertThat(p.nextCursor()).as("ends cleanly").isNull();
    }

    @Test
    void theFreshSlotsNeverRepeatAPostWithinASession() {
        for (int i = 1; i <= 30; i++) latest(i, "PUBLIC");
        List<String> all = new ArrayList<>();
        FeedPage p1 = page(FeedPipeline.Surface.FOR_YOU, 8, null, "s5");
        FeedPage p2 = page(FeedPipeline.Surface.FOR_YOU, 8, p1.nextCursor(), "s5");
        all.addAll(cardIds(p1)); all.addAll(cardIds(p2));
        assertThat(all).doesNotHaveDuplicates();
    }
}

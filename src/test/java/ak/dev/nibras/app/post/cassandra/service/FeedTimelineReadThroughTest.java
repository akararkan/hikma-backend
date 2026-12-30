package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.realtime.FeedRealtimePublisher;
import ak.dev.nibras.app.post.cassandra.repository.FeedByUserRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The followed timeline's read-through to posts_by_author (docs/feed-tabs/BACKEND.md): thin vs full slice, audience, paging, cap, breaker. */
class FeedTimelineReadThroughTest {

    final UUID viewer = UUID.randomUUID();
    final Instant t0 = Instant.parse("2026-12-20T10:00:00Z");
    final FeedByUserRepository feedRepo = mock(FeedByUserRepository.class);
    final PostByAuthorRepository byAuthor = mock(PostByAuthorRepository.class);
    final Map<UUID, List<PostByAuthorEntity>> store = new HashMap<>();
    final AtomicInteger authorReads = new AtomicInteger();
    final Set<UUID> authorsRead = Collections.synchronizedSet(new HashSet<>());
    ThreadPoolTaskExecutor executor;
    FeedTimelineService svc;
    FeedProperties props = new FeedProperties();

    @BeforeEach
    void wire() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8); executor.setMaxPoolSize(8); executor.setQueueCapacity(1000);
        executor.initialize();
        svc = new FeedTimelineService(feedRepo, byAuthor, mock(UserFollowRepository.class), mock(FeedRealtimePublisher.class),
                mock(StringRedisTemplate.class), mock(UserRepository.class), mock(CassandraNotificationService.class), executor);
        ReflectionTestUtils.setField(svc, "feedProps", props);
        when(byAuthor.firstPage(any(), anyInt())).thenAnswer(i -> read(i.getArgument(0), null, i.getArgument(1)));
        when(byAuthor.nextPage(any(), any(), anyInt())).thenAnswer(i -> read(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(feedRepo.firstPage(any(), anyInt())).thenReturn(List.of());
        when(feedRepo.nextPage(any(), any(), anyInt())).thenReturn(List.of());
    }

    @AfterEach
    void stop() { executor.shutdown(); }

    private List<PostByAuthorEntity> read(UUID author, Instant before, int limit) {
        if (!author.equals(viewer)) {                         // the viewer's own posts are read by the existing own-posts merge
            authorReads.incrementAndGet();
            authorsRead.add(author);
        }
        return store.getOrDefault(author, List.of()).stream()
                .filter(p -> before == null || p.getCreatedAt().isBefore(before))
                .sorted(Comparator.comparing(PostByAuthorEntity::getCreatedAt).reversed()).limit(limit).toList();
    }

    private PostByAuthorEntity post(UUID author, int minutes, String visibility) {
        PostByAuthorEntity p = PostByAuthorEntity.builder().authorId(author).createdAt(t0.plusSeconds(minutes * 60L)).postId(UUID.randomUUID())
                .postType("TEXT").visibility(visibility).textPreview("t").build();
        store.computeIfAbsent(author, k -> new ArrayList<>()).add(p);
        return p;
    }

    private FeedByUserEntity row(PostByAuthorEntity p) {
        return FeedByUserEntity.builder().userId(viewer).createdAt(p.getCreatedAt()).postId(p.getPostId()).authorId(p.getAuthorId())
                .postType("TEXT").entityType("POST").build();
    }

    @Test
    void aThinTimelineIsFilledFromTheFollowedAuthorsNewestFirst() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        PostByAuthorEntity a1 = post(a, 5, "PUBLIC"), b1 = post(b, 9, "PUBLIC"), c1 = post(c, 1, "PUBLIC"), a2 = post(a, 7, "PUBLIC");
        List<FeedByUserEntity> out = svc.followingTimeline(viewer, () -> List.of(a, b, c), null, 10);
        assertThat(out).extracting(FeedByUserEntity::getPostId).containsExactly(b1.getPostId(), a2.getPostId(), a1.getPostId(), c1.getPostId());
        assertThat(out).allMatch(r -> viewer.equals(r.getUserId()) && "POST".equals(r.getEntityType()));
    }

    @Test
    void aFullTimelineNeverTouchesThePostsOfTheAuthors() {
        UUID a = UUID.randomUUID();
        post(a, 1, "PUBLIC");
        List<FeedByUserEntity> full = new ArrayList<>();
        for (int i = 0; i < 5; i++) full.add(row(post(UUID.randomUUID(), 10 + i, "PUBLIC")));
        authorReads.set(0);
        when(feedRepo.firstPage(viewer, 5)).thenReturn(full);
        boolean[] asked = {false};
        List<FeedByUserEntity> out = svc.followingTimeline(viewer, () -> { asked[0] = true; return List.of(a); }, null, 5);
        assertThat(out).isEqualTo(full);
        assertThat(asked[0]).as("the followed list is not even computed").isFalse();
        assertThat(authorReads.get()).isZero();
    }

    @Test
    void aRowAlreadyFannedOutIsNotDuplicatedAndOnlyOnlyMeIsHeldBack() {
        UUID a = UUID.randomUUID(), me = viewer;
        PostByAuthorEntity both = post(a, 8, "PUBLIC"), hidden = post(a, 9, "ONLY_ME"), followers = post(a, 6, "FOLLOWERS"), own = post(me, 10, "PUBLIC");
        when(feedRepo.firstPage(viewer, 10)).thenReturn(List.of(row(both)));
        List<FeedByUserEntity> out = svc.followingTimeline(viewer, () -> List.of(a, me), null, 10);
        // the viewer's own post comes from the existing own-posts merge, once; ONLY_ME rows of OTHER authors never come through
        assertThat(out).extracting(FeedByUserEntity::getPostId).containsExactly(own.getPostId(), both.getPostId(), followers.getPostId());
        assertThat(out).extracting(FeedByUserEntity::getPostId).doesNotContain(hidden.getPostId());
    }

    @Test
    void pagingWithTheCursorDeliversEveryPostOnceNewestFirstWithNothingSkipped() {
        List<UUID> authors = new ArrayList<>();
        List<PostByAuthorEntity> all = new ArrayList<>();
        int minute = 0;
        for (int i = 0; i < 6; i++) authors.add(UUID.randomUUID());
        for (int n = 0; n < 40; n++) all.add(post(authors.get(n % 3 == 0 ? 0 : n % authors.size()), ++minute, "PUBLIC"));   // author 0 is very active
        List<UUID> expected = all.stream().sorted(Comparator.comparing(PostByAuthorEntity::getCreatedAt).reversed())
                .map(PostByAuthorEntity::getPostId).toList();

        List<UUID> seen = new ArrayList<>();
        Instant cursor = null;
        for (int page = 0; page < 60; page++) {
            List<FeedByUserEntity> rows = svc.followingTimeline(viewer, () -> authors, cursor, 7);
            if (rows.isEmpty()) break;
            rows.forEach(r -> seen.add(r.getPostId()));
            cursor = rows.get(rows.size() - 1).getCreatedAt();
        }
        assertThat(seen).as("no duplicates").doesNotHaveDuplicates();
        assertThat(seen).as("no skips, newest first").isEqualTo(expected);
    }

    @Test
    void aVeryActiveAuthorDoesNotHideOlderPostsOfOthersFromThePage() {
        UUID busy = UUID.randomUUID(), quiet = UUID.randomUUID();
        for (int i = 0; i < 30; i++) post(busy, 100 + i, "PUBLIC");
        PostByAuthorEntity old = post(quiet, 1, "PUBLIC");
        List<FeedByUserEntity> page = svc.followingTimeline(viewer, () -> List.of(busy, quiet), null, 20);
        // the busy author's read is full (8 rows): nothing older than the oldest of those 8 may be returned yet
        assertThat(page).extracting(FeedByUserEntity::getPostId).doesNotContain(old.getPostId());
        assertThat(page).hasSize(8);
    }

    @Test
    void atMostTheConfiguredNumberOfFollowedAuthorsIsRead() {
        props.getTimeline().setPullMaxAuthors(150);
        List<UUID> followed = new ArrayList<>();
        for (int i = 0; i < 400; i++) { UUID a = UUID.randomUUID(); followed.add(a); post(a, i + 1, "PUBLIC"); }
        List<FeedByUserEntity> out = svc.followingTimeline(viewer, () -> followed, null, 20);
        assertThat(authorsRead).hasSize(150);
        assertThat(followed.subList(0, 150)).containsAll(authorsRead);
        assertThat(out.size()).isLessThanOrEqualTo(20);
    }

    @Test
    void theReadThroughCanBeSwitchedOff() {
        UUID a = UUID.randomUUID();
        post(a, 1, "PUBLIC");
        props.getTimeline().setPullEnabled(false);
        assertThat(svc.followingTimeline(viewer, () -> List.of(a), null, 10)).isEmpty();
        assertThat(authorReads.get()).isZero();
    }

    @Test
    void repeatedFailuresOpenTheBreakerAndTheFanOutSliceIsServedMeanwhile() {
        UUID a = UUID.randomUUID();
        props.getTimeline().setPullBreakerFailures(2);
        props.getTimeline().setPullBreakerOpenMs(60_000);
        doThrow(new IllegalStateException("cassandra down")).when(byAuthor).firstPage(eq(a), anyInt());
        FeedByUserEntity fanned = row(post(UUID.randomUUID(), 3, "PUBLIC"));
        when(feedRepo.firstPage(viewer, 10)).thenReturn(List.of(fanned));
        assertThat(svc.followingTimeline(viewer, () -> List.of(a), null, 10)).containsExactly(fanned);
        assertThat(svc.followingTimeline(viewer, () -> List.of(a), null, 10)).containsExactly(fanned);
        clearInvocations(byAuthor);
        assertThat(svc.followingTimeline(viewer, () -> List.of(a), null, 10)).containsExactly(fanned);
        verify(byAuthor, never()).firstPage(eq(a), anyInt());                              // breaker open: no more reads
    }
}

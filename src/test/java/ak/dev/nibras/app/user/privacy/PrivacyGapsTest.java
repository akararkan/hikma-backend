package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.tag.ContentType;
import ak.dev.nibras.app.common.tag.entity.TagsByContentEntity;
import ak.dev.nibras.app.common.tag.repository.ContentByTagRepository;
import ak.dev.nibras.app.common.tag.repository.TagCounterRepository;
import ak.dev.nibras.app.common.tag.repository.TagsByContentRepository;
import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.common.tag.service.TagCounterService;
import ak.dev.nibras.app.post.cassandra.controller.CassandraFeedController;
import ak.dev.nibras.app.post.cassandra.controller.CassandraStoryController;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraHashtagService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryRealtimeEvent;
import ak.dev.nibras.app.post.realtime.StoryRealtimeService;
import ak.dev.nibras.app.rabbitmq.consumer.NotificationEventConsumer;
import ak.dev.nibras.app.rabbitmq.event.user.MentionSource;
import ak.dev.nibras.app.rabbitmq.event.user.UserMentionedEvent;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The four gaps closed after the first PA-B pass (docs/privacy/PRIVATE_ACCOUNTS.md §12, changelog). */
class PrivacyGapsTest {

    static final UUID OWNER = UUID.randomUUID(), FOLLOWER = UUID.randomUUID(), STRANGER = UUID.randomUUID();

    /** OWNER is private; FOLLOWER follows OWNER. */
    static final PrivateAccounts WORLD = new PrivateAccounts() {
        @Override public boolean isPrivate(UUID u) { return OWNER.equals(u); }
        @Override public Set<UUID> privateAmong(Collection<UUID> ids) {
            return ids.contains(OWNER) ? Set.of(OWNER) : Set.of();
        }
        @Override public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) {
            if (!owners.contains(OWNER) || OWNER.equals(viewer) || FOLLOWER.equals(viewer)) return Set.of();
            return Set.of(OWNER);
        }
    };

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    static void signIn(UUID id) {
        SecurityContextHolder.clearContext();
        if (id == null) return;
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@t.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    // ── (1) story live-update stream ─────────────────────────────────────────

    @Test
    void storyCanViewByIdFollowsTheStoryRules() {
        CassandraStoryService stories = mock(CassandraStoryService.class, CALLS_REAL_METHODS);
        StoryLookupRepository lookup = mock(StoryLookupRepository.class);
        ReflectionTestUtils.setField(stories, "storyLookupRepo", lookup);
        stories.setPrivateAccounts(WORLD);
        UUID story = UUID.randomUUID();
        StoryLookupEntity meta = new StoryLookupEntity();
        meta.setStoryId(story); meta.setAuthorId(OWNER); meta.setVisibility("PUBLIC");
        meta.setExpiresAt(Instant.now().plusSeconds(3600));
        when(lookup.findById(story)).thenReturn(Optional.of(meta));
        assertThat(stories.canViewStory(story, FOLLOWER)).isTrue();
        assertThat(stories.canViewStory(story, OWNER)).isTrue();
        assertThat(stories.canViewStory(story, STRANGER)).isFalse();
        assertThat(stories.canViewStory(story, null)).isFalse();
        assertThat(stories.canViewStory(UUID.randomUUID(), FOLLOWER)).as("unknown story").isFalse();
        meta.setExpiresAt(Instant.now().minusSeconds(1));
        assertThat(stories.canViewStory(story, FOLLOWER)).as("expired").isFalse();
        assertThat(stories.canViewStory(story, OWNER)).as("owner still sees an expired story").isTrue();
    }

    @Test
    void storySubscribeIsRefusedForNonFollowers() {
        CassandraStoryController c = mock(CassandraStoryController.class, CALLS_REAL_METHODS);
        CassandraStoryService stories = mock(CassandraStoryService.class);
        StoryRealtimeService realtime = mock(StoryRealtimeService.class);
        ReflectionTestUtils.setField(c, "storyService", stories);
        ReflectionTestUtils.setField(c, "storyRealtimeService", realtime);
        UUID story = UUID.randomUUID();
        when(stories.canViewStory(story, STRANGER)).thenReturn(false);
        when(stories.canViewStory(story, FOLLOWER)).thenReturn(true);
        signIn(STRANGER);
        assertThatThrownBy(() -> c.stream(story, null, new org.springframework.mock.web.MockHttpServletResponse()))
                .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
        verify(realtime, never()).subscribe(any(), any());
        signIn(FOLLOWER);
        c.stream(story, null, new org.springframework.mock.web.MockHttpServletResponse());
        verify(realtime).subscribe(story, FOLLOWER);
    }

    @Test
    void everyStoryEventIsRecheckedPerViewerAndLostAccessEndsTheStream() {
        StoryRealtimeService rt = new StoryRealtimeService(mock(ak.dev.nibras.app.post.realtime.StoryRealtimePublisher.class),
                mock(ak.dev.nibras.app.post.realtime.StoryRealtimeBroadcaster.class));
        UUID story = UUID.randomUUID();
        Set<UUID> allowed = new HashSet<>(Set.of(FOLLOWER, STRANGER));
        AtomicInteger checks = new AtomicInteger();
        rt.setAccess((s, v) -> { checks.incrementAndGet(); return allowed.contains(v); });
        rt.subscribe(story, FOLLOWER);
        rt.subscribe(story, STRANGER);
        StoryRealtimeEvent ev = StoryRealtimeEvent.builder().storyId(story).build();

        rt.broadcast(story, ev);
        assertThat(checks.get()).as("one check per viewer per event").isEqualTo(2);

        allowed.remove(STRANGER);                       // e.g. the owner went private / removed the follower
        rt.broadcast(story, ev);
        assertThat(checks.get()).isEqualTo(4);
        @SuppressWarnings("unchecked")
        Map<UUID, List<?>> topics = (Map<UUID, List<?>>) ReflectionTestUtils.getField(rt, "topics");
        assertThat(topics.get(story)).as("the viewer who lost access was disconnected").hasSize(1);

        rt.broadcast(story, ev);
        assertThat(checks.get()).as("only the remaining viewer is checked").isEqualTo(5);
    }

    // ── (2) legacy trending-tag counts ───────────────────────────────────────

    ContentTagService tags(TagCounterService counters, TagsByContentRepository byContent, CqlOperations cql) {
        ContentTagService svc = new ContentTagService(mock(ContentByTagRepository.class), byContent,
                mock(TagCounterRepository.class), counters, cql);
        svc.setPrivateAccounts(WORLD);
        return svc;
    }

    @Test
    void privateAuthorsPostsAreIndexedButNeverCounted() {
        TagCounterService counters = mock(TagCounterService.class);
        ContentTagService svc = tags(counters, mock(TagsByContentRepository.class), mock(CqlOperations.class));
        svc.tag(ContentType.POST, UUID.randomUUID(), OWNER, "p", Instant.now(), List.of("fiqh"));
        svc.tag(ContentType.REEL, UUID.randomUUID(), OWNER, "r", Instant.now(), List.of("fiqh"));
        verify(counters, never()).increment(any(), any());
        svc.tag(ContentType.RESEARCH, UUID.randomUUID(), OWNER, "paper", Instant.now(), List.of("fiqh"));
        verify(counters).increment(ContentType.SCOPE_ALL, "fiqh");     // research always counts
        verify(counters).increment("RESEARCH", "fiqh");
        svc.tag(ContentType.POST, UUID.randomUUID(), STRANGER, "public", Instant.now(), List.of("hajj"));
        verify(counters).increment("POST", "hajj");
    }

    @Test
    void untagDecrementsOnlyCountedItems() {
        TagCounterService counters = mock(TagCounterService.class);
        TagsByContentRepository byContent = mock(TagsByContentRepository.class);
        CqlOperations cql = mock(CqlOperations.class);
        ContentTagService svc = tags(counters, byContent, cql);
        UUID privatePost = UUID.randomUUID(), publicPost = UUID.randomUUID();
        Instant t = Instant.now();
        when(byContent.findByContentId(privatePost)).thenReturn(List.of(
                TagsByContentEntity.builder().contentId(privatePost).tag("fiqh").contentType("POST").createdAt(t).build()));
        when(byContent.findByContentId(publicPost)).thenReturn(List.of(
                TagsByContentEntity.builder().contentId(publicPost).tag("fiqh").contentType("POST").createdAt(t).build()));
        when(cql.queryForObject(anyString(), any(org.springframework.data.cassandra.core.cql.RowMapper.class), eq("fiqh"), eq(t), eq(privatePost))).thenReturn(OWNER);
        when(cql.queryForObject(anyString(), any(org.springframework.data.cassandra.core.cql.RowMapper.class), eq("fiqh"), eq(t), eq(publicPost))).thenReturn(STRANGER);
        svc.untag(privatePost);
        verify(counters, never()).decrement(any(), any());
        svc.untag(publicPost);
        verify(counters).decrement(ContentType.SCOPE_ALL, "fiqh");
        verify(counters).decrement("POST", "fiqh");
    }

    @Test
    void privacySwitchMovesExistingItemsOutOfAndBackIntoTheCounters() {
        TagCounterService counters = mock(TagCounterService.class);
        TagsByContentRepository byContent = mock(TagsByContentRepository.class);
        ContentTagService svc = tags(counters, byContent, mock(CqlOperations.class));
        PostByAuthorRepository posts = mock(PostByAuthorRepository.class);
        UUID p1 = UUID.randomUUID(), p2 = UUID.randomUUID();
        when(posts.firstPage(OWNER, 200)).thenReturn(List.of(
                PostByAuthorEntity.builder().authorId(OWNER).postId(p1).createdAt(Instant.now()).build(),
                PostByAuthorEntity.builder().authorId(OWNER).postId(p2).createdAt(Instant.now()).build()));
        when(byContent.findByContentId(p1)).thenReturn(List.of(
                TagsByContentEntity.builder().contentId(p1).tag("fiqh").contentType("POST").build(),
                TagsByContentEntity.builder().contentId(p1).tag("hajj").contentType("POST").build()));
        when(byContent.findByContentId(p2)).thenReturn(List.of(
                TagsByContentEntity.builder().contentId(p2).tag("fiqh").contentType("REEL").build()));
        assertThat(svc.rebalanceForPrivacySwitch(OWNER, true, posts)).isEqualTo(3);
        verify(counters, times(2)).addDelta(ContentType.SCOPE_ALL, "fiqh", -1);
        verify(counters).addDelta("POST", "hajj", -1);
        verify(counters).addDelta("REEL", "fiqh", -1);
        assertThat(svc.rebalanceForPrivacySwitch(OWNER, false, posts)).isEqualTo(3);
        verify(counters, times(2)).addDelta(ContentType.SCOPE_ALL, "fiqh", 1);
    }

    @Test
    void newEngineCountsCarryThePrivateAccountPredicate() throws Exception {
        String pred = PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE;
        assertThat(pred).contains("user_account_privacy").contains("sd.author_id").contains("is_private");
        for (String file : List.of("search/tag/TagService.java", "search/index/PgSearchEngine.java", "search/api/TrendingService.java")) {
            String src = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/ak/dev/nibras/app", file));
            assertThat(src).as(file).contains("PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE");
        }
    }

    // ── (3) mentions ─────────────────────────────────────────────────────────

    @Test
    void aPrivatePostMentionsOnlyPeopleWhoCanSeeIt() {
        User follower = User.builder().id(FOLLOWER).username("f").build();
        User stranger = User.builder().id(STRANGER).username("s").build();
        List<User> resolved = new ArrayList<>(List.of(follower, stranger));
        CassandraHashtagService.keepOnlyThoseWhoCanSee(resolved, OWNER, WORLD);
        assertThat(resolved).extracting(User::getId).containsExactly(FOLLOWER);

        List<User> publicPost = new ArrayList<>(List.of(follower, stranger));
        CassandraHashtagService.keepOnlyThoseWhoCanSee(publicPost, STRANGER, WORLD);
        assertThat(publicPost).hasSize(2);

        List<User> failing = new ArrayList<>(List.of(follower));
        CassandraHashtagService.keepOnlyThoseWhoCanSee(failing, OWNER, new PrivateAccounts() {
            @Override public boolean isPrivate(UUID u) { throw new RuntimeException("db"); }
            @Override public Set<UUID> privateAmong(Collection<UUID> ids) { throw new RuntimeException("db"); }
            @Override public Set<UUID> hiddenFor(UUID v, Collection<UUID> o) { throw new RuntimeException("db"); }
        });
        assertThat(failing).as("fail closed").isEmpty();
    }

    @Test
    void commentMentionsOnAPrivatePostResolveTheOwner() {
        NotificationEventConsumer consumer = mock(NotificationEventConsumer.class, CALLS_REAL_METHODS);
        PostByIdRepository posts = mock(PostByIdRepository.class);
        consumer.setPostsById(posts);
        consumer.setPrivateAccounts(WORLD);
        UUID privatePost = UUID.randomUUID(), publicPost = UUID.randomUUID();
        PostByIdEntity pp = new PostByIdEntity(); pp.setId(privatePost); pp.setAuthorId(OWNER);
        PostByIdEntity pub = new PostByIdEntity(); pub.setId(publicPost); pub.setAuthorId(STRANGER);
        when(posts.findById(privatePost)).thenReturn(Optional.of(pp));
        when(posts.findById(publicPost)).thenReturn(Optional.of(pub));
        UserMentionedEvent onPrivate = UserMentionedEvent.builder().sourceType(MentionSource.POST_COMMENT)
                .sourceId(UUID.randomUUID()).sourceParentId(privatePost).mentionerId(FOLLOWER).build();
        UserMentionedEvent onPublic = UserMentionedEvent.builder().sourceType(MentionSource.POST_COMMENT)
                .sourceId(UUID.randomUUID()).sourceParentId(publicPost).mentionerId(FOLLOWER).build();
        UserMentionedEvent onResearch = UserMentionedEvent.builder().sourceType(MentionSource.RESEARCH)
                .sourceId(UUID.randomUUID()).mentionerId(OWNER).build();
        assertThat(consumer.privatePostOwner(onPrivate)).isEqualTo(OWNER);
        assertThat(consumer.privatePostOwner(onPublic)).isNull();
        assertThat(consumer.privatePostOwner(onResearch)).as("research stays public").isNull();
        when(posts.findById(privatePost)).thenThrow(new RuntimeException("cassandra down"));
        assertThat(consumer.privatePostOwner(onPrivate)).as("fail closed").isEqualTo(NotificationEventConsumer.UNKNOWN_OWNER);
    }

    @Test
    void mentionAutocompleteCarriesIdentityOnlyNeverContent() {
        Set<String> fields = new TreeSet<>();
        for (var f : ak.dev.nibras.app.common.service.MentionSuggestionService.Suggestion.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) fields.add(f.getName());
        }
        assertThat(fields).containsExactly("avatarUrl", "fullName", "id", "role", "username");
    }

    // ── (4) reactions / saves lists ──────────────────────────────────────────

    CassandraFeedController feed(String mode) {
        CassandraFeedController c = mock(CassandraFeedController.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(c, "reactionService", mock(CassandraReactionService.class));
        ReflectionTestUtils.setField(c, "saveService", mock(ak.dev.nibras.app.post.cassandra.service.CassandraSaveService.class));
        ReflectionTestUtils.setField(c, "hydrator", mock(ak.dev.nibras.app.post.cassandra.service.PostHydrator.class));
        c.setPrivateAccounts(WORLD);
        PrivateAccountProperties p = new PrivateAccountProperties();
        p.setReactionsList(mode);
        c.setPrivacyProps(p);
        return c;
    }

    @Test
    void savedPostsAreAlwaysOwnerOnly() {
        CassandraFeedController c = feed("ACCOUNT_PRIVACY");
        signIn(STRANGER);
        assertThatThrownBy(() -> c.userSaves(FOLLOWER, 20, null)).hasFieldOrPropertyWithValue("errorCode", "LIST_OWNER_ONLY");
        signIn(null);
        assertThatThrownBy(() -> c.userSaves(FOLLOWER, 20, null)).hasFieldOrPropertyWithValue("errorCode", "LIST_OWNER_ONLY");
        signIn(FOLLOWER);
        assertThat(c.userSaves(FOLLOWER, 20, null)).isNotNull();
    }

    @Test
    void reactionHistoryIsOwnerOnlyByDefault() {
        CassandraFeedController c = feed("OWNER_ONLY");
        signIn(STRANGER);
        assertThatThrownBy(() -> c.userReactions(FOLLOWER, 20)).hasFieldOrPropertyWithValue("errorCode", "LIST_OWNER_ONLY");
        signIn(FOLLOWER);
        assertThat(c.userReactions(FOLLOWER, 20)).isNotNull();
    }

    @Test
    void reactionHistoryInAccountPrivacyModeFollowsTheAccount() {
        CassandraFeedController c = feed("ACCOUNT_PRIVACY");
        signIn(STRANGER);
        assertThat(c.userReactions(FOLLOWER, 20)).as("public account").isNotNull();
        assertThatThrownBy(() -> c.userReactions(OWNER, 20)).as("private account, not a follower")
                .hasFieldOrPropertyWithValue("errorCode", "LIST_OWNER_ONLY");
        signIn(FOLLOWER);
        assertThat(c.userReactions(OWNER, 20)).as("approved follower").isNotNull();
    }
}

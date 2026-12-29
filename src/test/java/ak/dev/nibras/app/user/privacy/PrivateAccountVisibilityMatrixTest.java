package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.tag.controller.TagController;
import ak.dev.nibras.app.common.tag.entity.ContentByTagEntity;
import ak.dev.nibras.app.common.tag.repository.TrendingTagRepository;
import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.feed.reels.viewer.ReelSharePageController;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerProperties;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.PostFacts;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.post.cassandra.controller.CassandraFeedController;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.settings.privacy.service.MuteService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.*;
import ak.dev.nibras.app.user.service.impl.UserSocialServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * docs/privacy/PRIVATE_ACCOUNTS.md §2 in executable form: one PRIVATE owner, six kinds of viewer, every surface that
 * shows the owner's content. Only the owner and an approved follower ever see it. A pending request grants nothing;
 * a blocked viewer and anonymous visitors see nothing. Each surface runs its REAL gate code against the REAL
 * {@link AccountPrivacyService} (only the store and repositories are mocked).
 */
@SuppressWarnings("unchecked")
class PrivateAccountVisibilityMatrixTest {

    enum Viewer { ANONYMOUS, STRANGER, REQUESTER, FOLLOWER, BLOCKED, SELF }

    static final UUID OWNER = UUID.randomUUID();
    static final UUID FOLLOWER = UUID.randomUUID();
    static final UUID REQUESTER = UUID.randomUUID();
    static final UUID STRANGER = UUID.randomUUID();
    static final UUID BLOCKED = UUID.randomUUID();

    AccountPrivacyService privacy;
    AccountPrivacyStore store;

    static UUID idOf(Viewer v) {
        return switch (v) {
            case ANONYMOUS -> null;
            case STRANGER -> STRANGER;
            case REQUESTER -> REQUESTER;
            case FOLLOWER -> FOLLOWER;
            case BLOCKED -> BLOCKED;
            case SELF -> OWNER;
        };
    }

    static boolean expectedVisible(Viewer v) { return v == Viewer.FOLLOWER || v == Viewer.SELF; }

    @BeforeEach
    void world() {
        store = mock(AccountPrivacyStore.class);
        when(store.privateCount()).thenReturn(1L);
        when(store.privateAmong(anyCollection())).thenAnswer(i -> {
            Set<UUID> out = new HashSet<>();
            if (((Collection<UUID>) i.getArgument(0)).contains(OWNER)) out.add(OWNER);
            return out;
        });
        when(store.followedAmong(any(), anyCollection())).thenAnswer(i ->
                FOLLOWER.equals(i.getArgument(0)) ? Set.of(OWNER) : Set.of());
        when(store.requestedAmong(eq(REQUESTER), anyCollection())).thenReturn(Set.of(OWNER));
        PrivateAccountProperties props = new PrivateAccountProperties();
        props.setAnyPrivateCacheSeconds(0);
        ObjectProvider<Object> none = mock(ObjectProvider.class);
        privacy = new AccountPrivacyService(store, props, mock(UserFollowRepository.class), mock(UserRepository.class),
                (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, Clock.systemUTC());
    }

    @AfterEach
    void clearAuth() { SecurityContextHolder.clearContext(); }

    static void signIn(UUID id) {
        SecurityContextHolder.clearContext();
        if (id == null) return;
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    // ── feed v2 / Reels engine / trending / search v2 + tag pages v2 (all use EligibilityService) ──

    @ParameterizedTest(name = "feed/reels/search gate — {0}")
    @EnumSource(value = Viewer.class, names = {"STRANGER", "REQUESTER", "FOLLOWER", "BLOCKED", "SELF"})
    void eligibility(Viewer v) {
        ProfileLookup profiles = mock(ProfileLookup.class);
        when(profiles.bulk(any())).thenReturn(Map.of(OWNER,
                new ProfileLookup.Profile(OWNER, "owner", "Owner", null, "USER", false, true, "en", null)));
        EligibilityService elig = new EligibilityService(mock(UserBlockRepository.class), mock(MuteService.class),
                mock(FeedPreferenceStore.class), profiles);
        elig.setPrivateAccounts(privacy);
        UUID viewer = idOf(v);
        Set<UUID> blocked = v == Viewer.BLOCKED ? Set.of(OWNER) : Set.of();
        Set<UUID> followed = v == Viewer.FOLLOWER ? Set.of(OWNER) : Set.of();
        ViewerFilter f = new ViewerFilter(viewer, blocked, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        UUID post = UUID.randomUUID();
        Set<UUID> ok = elig.eligiblePosts(f, List.of(new PostFacts(post, OWNER, "PUBLISHED", "PUBLIC", null, "POST")), followed, null);
        assertThat(ok.contains(post)).as(v.name()).isEqualTo(expectedVisible(v));
    }

    // ── stories ────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "story — {0}")
    @EnumSource(Viewer.class)
    void stories(Viewer v) {
        CassandraStoryService stories = mock(CassandraStoryService.class, CALLS_REAL_METHODS);
        stories.setPrivateAccounts(privacy);
        StoryByAuthorEntity s = StoryByAuthorEntity.builder().authorId(OWNER).visibility("PUBLIC").build();
        assertThat(stories.canView(s, idOf(v))).as(v.name()).isEqualTo(expectedVisible(v));
    }

    // ── home feed / explore / profile feed / saved (PostHydrator list paths) ─

    @ParameterizedTest(name = "post lists — {0}")
    @EnumSource(Viewer.class)
    void postLists(Viewer v) {
        UserRepository users = mock(UserRepository.class);
        PostByIdRepository byId = mock(PostByIdRepository.class);
        PostCounterRepository counters = mock(PostCounterRepository.class);
        PostHydrator hydrator = new PostHydrator(users, mock(ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService.class),
                mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class), byId, counters,
                mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class),
                mock(CommentReactionRepository.class), mock(SaveLookupRepository.class));
        hydrator.setPrivateAccounts(privacy);
        UUID publicAuthor = UUID.randomUUID();
        PostByIdEntity priv = post(OWNER), pub = post(publicAuthor);
        when(byId.findAllById(anySet())).thenReturn(List.of(priv, pub));
        when(users.findAllById(anySet())).thenReturn(List.of());
        signIn(idOf(v));
        List<FeedItemResponse> out = hydrator.hydrateByIds(List.of(priv.getId(), pub.getId()));
        assertThat(out).extracting(FeedItemResponse::id).contains(pub.getId());       // public posts always pass
        assertThat(out.stream().anyMatch(i -> i.id().equals(priv.getId()))).as(v.name()).isEqualTo(expectedVisible(v));
    }

    // ── post point read + every interaction (likes, comments, saves, shares, views) ──

    @ParameterizedTest(name = "post point read — {0}")
    @EnumSource(Viewer.class)
    void postPointRead(Viewer v) {
        CassandraFeedController c = mock(CassandraFeedController.class, CALLS_REAL_METHODS);
        CassandraPostService posts = mock(CassandraPostService.class);
        PostHydrator hydrator = mock(PostHydrator.class);
        ReflectionTestUtils.setField(c, "postService", posts);
        ReflectionTestUtils.setField(c, "hydrator", hydrator);
        c.setPrivateAccounts(privacy);
        PostByIdEntity p = post(OWNER);
        when(posts.getById(p.getId())).thenReturn(p);
        signIn(idOf(v));
        ResponseEntity<?> r = c.get(p.getId());
        assertThat(r.getStatusCode().value()).as(v.name()).isEqualTo(expectedVisible(v) ? 200 : 404);
        // interactions go through the same gate (requireLivePost) → 404 for non-followers
        if (!expectedVisible(v)) {
            assertThatThrownBy(() -> c.listComments(p.getId(), 20, null, "oldest", 0, null))
                    .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
            assertThatThrownBy(() -> c.shares(p.getId(), 20))
                    .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
        }
    }

    // ── follower / following lists ─────────────────────────────────────────

    @ParameterizedTest(name = "follower lists — {0}")
    @EnumSource(Viewer.class)
    void followerLists(Viewer v) {
        UserRepository users = mock(UserRepository.class);
        UserFollowRepository follows = mock(UserFollowRepository.class);
        User owner = User.builder().id(OWNER).username("owner").fname("O").lname("W").email("o@test.local").build();
        when(users.findActiveById(OWNER)).thenReturn(Optional.of(owner));
        when(follows.findFollowers(eq(OWNER), any())).thenReturn(Page.empty());
        when(follows.findFollowing(eq(OWNER), any())).thenReturn(Page.empty());
        UserSocialServiceImpl social = new UserSocialServiceImpl(users, follows, mock(UserBlockRepository.class),
                mock(ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle.class), mock(UserRestrictionRepository.class),
                mock(ak.dev.nibras.app.user.mapper.UserMapper.class),
                mock(ak.dev.nibras.app.rabbitmq.publisher.UserEventPublisher.class),
                mock(ak.dev.nibras.app.post.cassandra.service.FeedTimelineService.class),
                mock(ak.dev.nibras.app.activity.service.UserActivityService.class),
                mock(ak.dev.nibras.app.user.search.service.UserSearchService.class),
                mock(ak.dev.nibras.app.post.cassandra.service.FriendSuggestionService.class), privacy);
        signIn(idOf(v));
        if (expectedVisible(v)) {
            assertThat(social.getFollowers(OWNER, PageRequest.of(0, 20))).isEmpty();
            assertThat(social.getFollowing(OWNER, PageRequest.of(0, 20))).isEmpty();
        } else {
            assertThatThrownBy(() -> social.getFollowers(OWNER, PageRequest.of(0, 20)))
                    .hasFieldOrPropertyWithValue("errorCode", "ACCOUNT_PRIVATE");
            assertThatThrownBy(() -> social.getFollowing(OWNER, PageRequest.of(0, 20)))
                    .hasFieldOrPropertyWithValue("errorCode", "ACCOUNT_PRIVATE");
        }
    }

    // ── legacy tag page ────────────────────────────────────────────────────

    @ParameterizedTest(name = "legacy tag page — {0}")
    @EnumSource(Viewer.class)
    void legacyTagPage(Viewer v) {
        ContentTagService tags = mock(ContentTagService.class);
        UUID privPost = UUID.randomUUID(), research = UUID.randomUUID();
        Instant now = Instant.now();
        when(tags.contentForTag(eq("fiqh"), anyInt())).thenReturn(List.of(
                ContentByTagEntity.builder().tag("fiqh").createdAt(now).contentId(privPost).contentType("POST").authorId(OWNER).build(),
                ContentByTagEntity.builder().tag("fiqh").createdAt(now.minusSeconds(1)).contentId(research).contentType("RESEARCH").authorId(OWNER).build()));
        TagController tc = new TagController(mock(TrendingTagRepository.class), tags,
                mock(ak.dev.nibras.app.search.tag.LegacyTagGate.class));
        tc.setPrivateAccounts(privacy);
        signIn(idOf(v));
        List<TagController.TaggedContent> items = (List<TagController.TaggedContent>) tc.content("fiqh", 20, null).get("items");
        assertThat(items).extracting(TagController.TaggedContent::contentId).contains(research);   // research stays public
        assertThat(items.stream().anyMatch(i -> i.contentId().equals(privPost))).as(v.name()).isEqualTo(expectedVisible(v));
        assertThat((String) tc.content("fiqh", 20, null).get("nextCursor")).isNotBlank();         // cursor still advances
    }

    // ── public share page (always anonymous) ──────────────────────────────

    @ParameterizedTest(name = "share page — private={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void sharePage(boolean isPrivate) {
        UUID reel = UUID.randomUUID();
        UUID author = isPrivate ? OWNER : UUID.randomUUID();
        PostByIdRepository posts = mock(PostByIdRepository.class);
        ReelMetaStore meta = mock(ReelMetaStore.class);
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setAuthorId(author); p.setPostType("REEL"); p.setStatus("PUBLISHED"); p.setVisibility("PUBLIC");
        p.setTextContent("caption"); p.setThumbnailUrl("https://cdn/p.jpg");
        when(posts.findById(reel)).thenReturn(Optional.of(p));
        when(meta.one(reel)).thenReturn(Optional.empty());
        when(meta.people(anyCollection())).thenReturn(Map.of(author,
                new ReelMetaStore.Person(author, "sara.k", "Sara", null, true, false, true)));
        ReelSharePageController page = new ReelSharePageController(posts, meta, new ReelViewerProperties(),
                mock(ObjectProvider.class), mock(ObjectProvider.class));
        page.setPrivateAccounts(privacy);
        ResponseEntity<String> r = page.page(reel.toString());
        if (isPrivate) {
            assertThat(r.getStatusCode().value()).isEqualTo(404);
            assertThat(r.getBody()).doesNotContain("og:title").doesNotContain("sara.k").doesNotContain("caption");
        } else {
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(r.getBody()).contains("og:title");
        }
    }

    // ─────────────────────────────────────────────────────────────────────

    static PostByIdEntity post(UUID author) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID()); p.setAuthorId(author); p.setStatus("PUBLISHED"); p.setVisibility("PUBLIC");
        p.setPostType("POST"); p.setTextContent("hello"); p.setCreatedAt(Instant.now());
        return p;
    }
}

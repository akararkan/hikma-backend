package ak.dev.nibras.app.post.audience;

import ak.dev.nibras.app.post.cassandra.controller.CassandraFeedController;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.privacy.AccountPrivacyStore;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.ResponseEntity;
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

/**
 * "Only me" and "Followers" posts (owner, 2026-12-26): every viewer against every audience, on the post page, its
 * comments and replies, and the profile list. Invented ids only; nothing touches a database.
 */
class PostAudienceMatrixTest {

    static final UUID AUTHOR = UUID.randomUUID();
    static final UUID FOLLOWER = UUID.randomUUID();
    static final UUID STRANGER = UUID.randomUUID();

    /** The follow graph: FOLLOWER follows AUTHOR, nobody else follows anybody. */
    static final PostAudience.FollowGraph GRAPH = (viewer, authors) ->
            FOLLOWER.equals(viewer) && authors.contains(AUTHOR) ? Set.of(AUTHOR) : Set.of();

    @AfterEach
    void signOut() { SecurityContextHolder.clearContext(); }

    static UUID viewer(String who) {
        return switch (who) {
            case "anonymous" -> null;
            case "stranger" -> STRANGER;
            case "follower" -> FOLLOWER;
            case "author" -> AUTHOR;
            default -> throw new IllegalArgumentException(who);
        };
    }

    static void signIn(UUID id, Role role) {
        SecurityContextHolder.clearContext();
        if (id == null) return;
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@test.local").build();
        u.setRole(role);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    static PostByIdEntity post(String visibility) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID()); p.setAuthorId(AUTHOR); p.setStatus("PUBLISHED"); p.setVisibility(visibility);
        p.setPostType("POST"); p.setTextContent("hello"); p.setCreatedAt(Instant.now());
        return p;
    }

    // ── the rule ─────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0} sees a {1} post: {2}")
    @CsvSource({
            "anonymous, PUBLIC, true",   "stranger, PUBLIC, true",   "follower, PUBLIC, true",   "author, PUBLIC, true",
            "anonymous, FOLLOWERS_ONLY, false", "stranger, FOLLOWERS_ONLY, false",
            "follower, FOLLOWERS_ONLY, true",   "author, FOLLOWERS_ONLY, true",
            "anonymous, ONLY_ME, false", "stranger, ONLY_ME, false", "follower, ONLY_ME, false", "author, ONLY_ME, true",
    })
    void rule(String who, String visibility, boolean visible) {
        PostAudience audience = new PostAudience(GRAPH);
        assertThat(audience.canSee(viewer(who), AUTHOR, visibility)).isEqualTo(visible);
        PostByIdEntity p = post(visibility);
        Set<UUID> hidden = audience.hiddenAmong(viewer(who), List.of(p),
                PostByIdEntity::getId, PostByIdEntity::getAuthorId, PostByIdEntity::getVisibility);
        assertThat(hidden.contains(p.getId())).isEqualTo(!visible);
    }

    @Test
    void oldBlankValuesArePublicAndUnknownValuesArePrivate() {
        PostAudience audience = new PostAudience(GRAPH);
        assertThat(audience.canSee(STRANGER, AUTHOR, null)).isTrue();
        assertThat(audience.canSee(STRANGER, AUTHOR, " ")).isTrue();
        assertThat(audience.canSee(STRANGER, AUTHOR, "public")).isTrue();
        assertThat(audience.canSee(STRANGER, AUTHOR, "SOMETHING_NEW")).isFalse();
        assertThat(audience.canSee(AUTHOR, AUTHOR, "SOMETHING_NEW")).isTrue();
        assertThat(audience.canSee(FOLLOWER, AUTHOR, "followers")).isTrue();
    }

    @Test
    void aFailingFollowLookupHidesFollowersOnlyPostsButNeverFromTheAuthor() {
        PostAudience audience = new PostAudience((v, a) -> { throw new IllegalStateException("db down"); });
        assertThat(audience.canSee(FOLLOWER, AUTHOR, "FOLLOWERS_ONLY")).isFalse();
        assertThat(audience.canSee(AUTHOR, AUTHOR, "FOLLOWERS_ONLY")).isTrue();
        assertThat(audience.canSee(FOLLOWER, AUTHOR, "PUBLIC")).isTrue();
    }

    @Test
    void onePageCostsOneFollowQueryAndNoneWithoutFollowersOnlyPosts() {
        AtomicInteger calls = new AtomicInteger();
        PostAudience audience = new PostAudience((v, a) -> { calls.incrementAndGet(); return GRAPH.followedAmong(v, a); });
        List<PostByIdEntity> page = List.of(post("FOLLOWERS_ONLY"), post("FOLLOWERS_ONLY"), post("PUBLIC"), post("ONLY_ME"));
        Set<UUID> hidden = audience.hiddenAmong(FOLLOWER, page, PostByIdEntity::getId, PostByIdEntity::getAuthorId, PostByIdEntity::getVisibility);
        assertThat(calls).hasValue(1);
        assertThat(hidden).containsExactly(page.get(3).getId());
        calls.set(0);
        audience.hiddenAmong(STRANGER, List.of(post("PUBLIC"), post("ONLY_ME")),
                PostByIdEntity::getId, PostByIdEntity::getAuthorId, PostByIdEntity::getVisibility);
        assertThat(calls).hasValue(0);
    }

    @Test
    void theSpringConstructorAsksTheRealFollowTable() {
        AccountPrivacyStore store = mock(AccountPrivacyStore.class);
        when(store.followedAmong(eq(FOLLOWER), anyCollection())).thenReturn(Set.of(AUTHOR));
        PostAudience audience = new PostAudience(store);
        assertThat(audience.canSee(FOLLOWER, AUTHOR, "FOLLOWERS_ONLY")).isTrue();
        assertThat(audience.canSee(STRANGER, AUTHOR, "FOLLOWERS_ONLY")).isFalse();
    }

    // ── the post page, comments and replies ──────────────────────────────

    CassandraFeedController controller(PostByIdEntity p, CassandraCommentService comments) {
        CassandraFeedController c = mock(CassandraFeedController.class, CALLS_REAL_METHODS);
        CassandraPostService posts = mock(CassandraPostService.class);
        when(posts.getById(p.getId())).thenReturn(p);
        ReflectionTestUtils.setField(c, "postService", posts);
        ReflectionTestUtils.setField(c, "hydrator", mock(PostHydrator.class));
        ReflectionTestUtils.setField(c, "commentService", comments);
        c.setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE);
        c.setPostAudience(new PostAudience(GRAPH));
        return c;
    }

    @ParameterizedTest(name = "post page — {0} opens a {1} post: {2}")
    @CsvSource({
            "anonymous, FOLLOWERS_ONLY, 404", "stranger, FOLLOWERS_ONLY, 404", "follower, FOLLOWERS_ONLY, 200", "author, FOLLOWERS_ONLY, 200",
            "anonymous, ONLY_ME, 404", "stranger, ONLY_ME, 404", "follower, ONLY_ME, 404", "author, ONLY_ME, 200",
            "stranger, PUBLIC, 200",
    })
    void postPage(String who, String visibility, int status) {
        PostByIdEntity p = post(visibility);
        UUID commentId = UUID.randomUUID();
        CassandraCommentService comments = mock(CassandraCommentService.class);
        when(comments.postIdOf(commentId)).thenReturn(p.getId());
        CassandraFeedController c = controller(p, comments);
        signIn(viewer(who), Role.USER);
        ResponseEntity<?> r = c.get(p.getId());
        assertThat(r.getStatusCode().value()).isEqualTo(status);
        if (status == 404) {
            // its comments, replies, share list and likes are as hidden as the post itself
            assertThatThrownBy(() -> c.listComments(p.getId(), 20, null, "oldest", 0, null))
                    .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
            assertThatThrownBy(() -> c.listReplies(commentId, 20))
                    .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
            assertThatThrownBy(() -> c.shares(p.getId(), 20))
                    .isInstanceOf(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class);
            verify(comments, never()).repliesFor(any(), anyInt());
        }
    }

    @Test
    void anAdminCanStillOpenAHiddenPostForModeration() {
        PostByIdEntity p = post("ONLY_ME");
        CassandraFeedController c = controller(p, mock(CassandraCommentService.class));
        signIn(STRANGER, Role.ADMIN);
        assertThat(c.get(p.getId()).getStatusCode().value()).isEqualTo(200);
    }

    // ── lists (home, explore, saved, profile: the shared post builder) ────

    PostHydrator hydrator(List<PostByIdEntity> posts) {
        UserRepository users = mock(UserRepository.class);
        PostByIdRepository byId = mock(PostByIdRepository.class);
        PostHydrator h = new PostHydrator(users, mock(ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService.class),
                mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class), byId, mock(PostCounterRepository.class),
                mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class),
                mock(CommentReactionRepository.class), mock(SaveLookupRepository.class));
        h.setPostAudience(new PostAudience(GRAPH));
        when(byId.findAllById(anySet())).thenAnswer(i -> {
            Set<UUID> ids = new HashSet<>(i.getArgument(0));
            return posts.stream().filter(p -> ids.contains(p.getId())).toList();
        });
        when(users.findAllById(anySet())).thenReturn(List.of());
        return h;
    }

    @ParameterizedTest(name = "lists — {0}")
    @CsvSource({"anonymous, 1", "stranger, 1", "follower, 2", "author, 3"})
    void lists(String who, int expected) {
        PostByIdEntity pub = post("PUBLIC"), fol = post("FOLLOWERS_ONLY"), me = post("ONLY_ME");
        PostHydrator h = hydrator(List.of(pub, fol, me));
        signIn(viewer(who), Role.USER);
        List<FeedItemResponse> out = h.hydrateByIds(List.of(pub.getId(), fol.getId(), me.getId()));
        assertThat(out).hasSize(expected);
        assertThat(out).extracting(FeedItemResponse::id).contains(pub.getId());
    }

    @Test
    void theProfileListFillsItsPagePastHiddenPosts() {
        // newest first: three "Only me" posts, then three public ones; a stranger asks for a page of 3
        List<PostByIdEntity> posts = new ArrayList<>();
        Instant t = Instant.parse("2026-12-20T12:00:00Z");
        for (int i = 0; i < 6; i++) {
            PostByIdEntity p = post(i < 3 ? "ONLY_ME" : "PUBLIC");
            p.setCreatedAt(t.minusSeconds(i * 60L));
            posts.add(p);
        }
        List<PostByAuthorEntity> rows = posts.stream().map(p -> PostByAuthorEntity.builder()
                .authorId(AUTHOR).createdAt(p.getCreatedAt()).postId(p.getId()).postType("POST")
                .visibility(p.getVisibility()).textPreview("hello").build()).toList();

        CassandraFeedController c = mock(CassandraFeedController.class, CALLS_REAL_METHODS);
        CassandraPostService service = mock(CassandraPostService.class);
        when(service.profileFeed(AUTHOR, 3)).thenReturn(rows.subList(0, 3));
        when(service.profileFeedAfter(AUTHOR, rows.get(2).getCreatedAt(), 3)).thenReturn(rows.subList(3, 6));
        ReflectionTestUtils.setField(c, "postService", service);
        ReflectionTestUtils.setField(c, "hydrator", hydrator(posts));

        signIn(STRANGER, Role.USER);
        List<FeedItemResponse> page = c.profileFeed(AUTHOR, 3, null);
        assertThat(page).extracting(FeedItemResponse::id)
                .containsExactly(posts.get(3).getId(), posts.get(4).getId(), posts.get(5).getId());

        signIn(AUTHOR, Role.USER);
        assertThat(c.profileFeed(AUTHOR, 3, null)).extracting(FeedItemResponse::id)
                .containsExactly(posts.get(0).getId(), posts.get(1).getId(), posts.get(2).getId());
    }
}

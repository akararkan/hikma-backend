package ak.dev.nibras.app.post.audience;

import ak.dev.nibras.app.common.controller.MentionController;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.controller.CassandraHashtagController;
import ak.dev.nibras.app.post.cassandra.controller.CassandraMediaController;
import ak.dev.nibras.app.post.cassandra.entity.MediaByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.MentionByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByHashtagEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.MentionByUserRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraHashtagService;
import ak.dev.nibras.app.post.cassandra.service.CassandraMediaService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The routes that serve raw index rows (hashtag page, mentions, a post's media) answer to the same audience rule as
 * the post page: "Only me" and "Followers" posts, held and deleted posts. Invented ids only.
 */
class VisiblePostsRoutesTest {

    static final UUID AUTHOR = UUID.randomUUID();
    static final UUID FOLLOWER = UUID.randomUUID();
    static final UUID STRANGER = UUID.randomUUID();

    PostByIdEntity pub, fol, me, held, deleted;
    PostByIdRepository repo;
    VisiblePosts visible;

    static PostByIdEntity post(String visibility, String status) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID()); p.setAuthorId(AUTHOR); p.setStatus(status); p.setVisibility(visibility);
        p.setPostType("POST"); p.setTextContent("hello"); p.setCreatedAt(Instant.now());
        return p;
    }

    @BeforeEach
    void world() {
        pub = post("PUBLIC", "PUBLISHED"); fol = post("FOLLOWERS_ONLY", "PUBLISHED"); me = post("ONLY_ME", "PUBLISHED");
        held = post("PUBLIC", "PENDING_REVIEW"); deleted = post("PUBLIC", "DELETED");
        List<PostByIdEntity> all = List.of(pub, fol, me, held, deleted);
        repo = mock(PostByIdRepository.class);
        when(repo.findAllById(anyIterable())).thenAnswer(i -> {
            Set<UUID> ids = new HashSet<>();
            ((Iterable<UUID>) i.getArgument(0)).forEach(ids::add);
            return all.stream().filter(p -> ids.contains(p.getId())).toList();
        });
        visible = new VisiblePosts(repo, new PostAudience((viewer, authors) ->
                FOLLOWER.equals(viewer) && authors.contains(AUTHOR) ? Set.of(AUTHOR) : Set.of()));
    }

    @AfterEach
    void signOut() { SecurityContextHolder.clearContext(); }

    static void signIn(UUID id) {
        SecurityContextHolder.clearContext();
        if (id == null) return;
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    List<UUID> ids() { return List.of(pub.getId(), fol.getId(), me.getId(), held.getId(), deleted.getId(), UUID.randomUUID()); }

    @Test
    void eachViewerSeesExactlyTheirAudience() {
        assertThat(visible.visibleAmong(null, ids())).containsExactlyInAnyOrder(pub.getId());
        assertThat(visible.visibleAmong(STRANGER, ids())).containsExactlyInAnyOrder(pub.getId());
        assertThat(visible.visibleAmong(FOLLOWER, ids())).containsExactlyInAnyOrder(pub.getId(), fol.getId());
        // the author sees their own held post too, never a deleted one
        assertThat(visible.visibleAmong(AUTHOR, ids())).containsExactlyInAnyOrder(pub.getId(), fol.getId(), me.getId(), held.getId());
    }

    @Test
    void aFailedLookupHidesThePage() {
        when(repo.findAllById(anyIterable())).thenThrow(new IllegalStateException("cassandra down"));
        assertThat(visible.visibleAmong(AUTHOR, ids())).isEmpty();
    }

    @Test
    void privateAccountsStillApply() {
        visible.setPrivateAccounts(new ak.dev.nibras.app.user.privacy.PrivateAccounts() {
            public boolean isPrivate(UUID u) { return AUTHOR.equals(u); }
            public Set<UUID> privateAmong(Collection<UUID> ids) { return ids.contains(AUTHOR) ? Set.of(AUTHOR) : Set.of(); }
            public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) {
                return FOLLOWER.equals(viewer) || AUTHOR.equals(viewer) || !owners.contains(AUTHOR) ? Set.of() : Set.of(AUTHOR);
            }
        });
        assertThat(visible.visibleAmong(STRANGER, ids())).isEmpty();
        assertThat(visible.visibleAmong(FOLLOWER, ids())).containsExactlyInAnyOrder(pub.getId(), fol.getId());
    }

    @Test
    void hashtagPageDropsHiddenPosts() {
        CassandraHashtagService tags = mock(CassandraHashtagService.class);
        List<PostByHashtagEntity> rows = new ArrayList<>();
        for (PostByIdEntity p : List.of(pub, fol, me, held)) {
            PostByHashtagEntity r = new PostByHashtagEntity();
            r.setPostId(p.getId()); r.setAuthorId(AUTHOR);
            rows.add(r);
        }
        when(tags.postsForTag("fiqh", 20)).thenReturn(rows);
        CassandraHashtagController c = new CassandraHashtagController(tags, mock(ak.dev.nibras.app.search.tag.LegacyTagGate.class));
        c.setVisiblePosts(visible);
        signIn(STRANGER);
        assertThat(c.postsForTag("fiqh", 20, null)).extracting(PostByHashtagEntity::getPostId).containsExactly(pub.getId());
        signIn(FOLLOWER);
        assertThat(c.postsForTag("fiqh", 20, null)).extracting(PostByHashtagEntity::getPostId).containsExactly(pub.getId(), fol.getId());
    }

    @Test
    void mentionsInsideHiddenPostsStopShowing() {
        MentionByUserRepository mentions = mock(MentionByUserRepository.class);
        UserRepository users = mock(UserRepository.class);
        when(users.findActiveWithProfileByIdIn(anyCollection())).thenReturn(List.of());
        MentionByUserEntity inPublic = mention("POST", pub.getId(), null);
        MentionByUserEntity inOnlyMe = mention("POST", me.getId(), null);
        MentionByUserEntity commentOnFollowersOnly = mention("POST_COMMENT", UUID.randomUUID(), fol.getId());
        MentionByUserEntity inResearch = mention("RESEARCH", UUID.randomUUID(), null);
        when(mentions.firstPage(eq(STRANGER), anyInt())).thenReturn(List.of(inPublic, inOnlyMe, commentOnFollowersOnly, inResearch));
        MentionController c = new MentionController(null, null, mentions, users);
        c.setVisiblePosts(visible);
        User stranger = User.builder().id(STRANGER).username("s").fname("S").lname("T").email("s@test.local").build();
        var out = c.myMentions(20, null, stranger).getBody();
        assertThat(out).extracting(MentionController.MentionOfMe::sourceType).containsExactly("POST", "RESEARCH");
        assertThat(out.get(0).sourceId()).isEqualTo(pub.getId());
    }

    MentionByUserEntity mention(String type, UUID postId, UUID parent) {
        MentionByUserEntity m = new MentionByUserEntity();
        m.setMentionedUserId(STRANGER); m.setPostId(postId); m.setSourceType(type); m.setSourceParentId(parent);
        m.setAuthorId(AUTHOR); m.setTextPreview("hi @s"); m.setCreatedAt(Instant.now());
        return m;
    }

    @Test
    void aHiddenPostsMediaListIsNotFound() {
        CassandraMediaService media = mock(CassandraMediaService.class);
        when(media.listFor(any())).thenReturn(List.of(new MediaByPostEntity()));
        CassandraMediaController c = new CassandraMediaController(media);
        c.setVisiblePosts(visible);
        signIn(STRANGER);
        assertThatThrownBy(() -> c.list(me.getId())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> c.list(fol.getId())).isInstanceOf(ResourceNotFoundException.class);
        assertThat(c.list(pub.getId())).hasSize(1);
        signIn(AUTHOR);
        assertThat(c.list(me.getId())).hasSize(1);
    }
}

package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.sharing.ShareMatrix.Unavailable;
import ak.dev.nibras.app.sharing.ShareMatrix.Visibility;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Nothing unapproved, private or held is ever offered, previewed or carded — and any lookup failure fails CLOSED. */
@SuppressWarnings("unchecked")
class ShareableContentServiceTest {

    PostByIdRepository posts = mock(PostByIdRepository.class);
    StoryLookupRepository stories = mock(StoryLookupRepository.class);
    ReelMetaStore reelMeta = mock(ReelMetaStore.class);
    UserRepository users = mock(UserRepository.class);
    UserBlockRepository blocks = mock(UserBlockRepository.class);
    UserFollowRepository follows = mock(UserFollowRepository.class);
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    ObjectProvider<PrivateAccounts> privateProvider = mock(ObjectProvider.class);
    ObjectProvider<MediaHoldService> holdsProvider = mock(ObjectProvider.class);
    PrivateAccounts privateAccounts = mock(PrivateAccounts.class);
    MediaHoldService holds = mock(MediaHoldService.class);
    ShareableContentService svc;

    UUID postId = UUID.randomUUID(), authorId = UUID.randomUUID(), stranger = UUID.randomUUID(), friend = UUID.randomUUID();
    User author;

    @BeforeEach void setUp() {
        author = User.builder().id(authorId).username("aryan").fname("Aryan").lname("K").build();
        when(users.findActiveById(authorId)).thenReturn(Optional.of(author));
        when(privateProvider.getIfAvailable()).thenReturn(privateAccounts);
        when(holdsProvider.getIfAvailable()).thenReturn(holds);
        when(follows.isFollowing(friend, authorId)).thenReturn(true);
        when(reelMeta.one(any())).thenReturn(Optional.empty());
        svc = new ShareableContentService(posts, stories, reelMeta, users, blocks, follows, jdbc, new ObjectMapper(), privateProvider, holdsProvider);
    }

    private PostByIdEntity post(String type, String status, String visibility) {
        return PostByIdEntity.builder().id(postId).authorId(authorId).postType(type).status(status).visibility(visibility)
                .textContent("A caption that is  longer\nthan nothing").thumbnailUrl("https://cdn.example/thumb.jpg")
                .mediaIds(List.of(UUID.randomUUID().toString())).build();
    }

    private void given(PostByIdEntity p) { when(posts.findById(postId)).thenReturn(Optional.of(p)); }

    @Test void aPublicApprovedPostIsSafeForCrawlersAndShowsItsThumbnail() {
        given(post("TEXT", "PUBLISHED", "PUBLIC"));
        ShareableContent c = svc.resolve(ShareContentType.POST, postId, null);
        assertThat(c.available()).isTrue();
        assertThat(c.publicToAnyone()).isTrue();
        assertThat(c.thumbnailUrl()).isEqualTo("https://cdn.example/thumb.jpg");
        assertThat(c.caption()).isEqualTo("A caption that is longer than nothing");     // whitespace collapsed
        assertThat(c.authorUsername()).isEqualTo("aryan");
    }

    @Test void pendingOrRejectedContentHasNoThumbnailAndIsNotApproved() {
        for (String status : new String[]{"PENDING_REVIEW", "DRAFT", "REJECTED", "PROCESSING"}) {
            given(post("TEXT", status, "PUBLIC"));
            ShareableContent c = svc.resolve(ShareContentType.POST, postId, authorId);
            assertThat(c.approved()).as(status).isFalse();
            assertThat(c.thumbnailUrl()).as(status + " must never expose a derivative").isNull();
            assertThat(c.publicToAnyone()).as(status).isFalse();
            assertThat(c.available()).as(status).isFalse();
        }
    }

    @Test void aHeldMediaAssetMakesTheItemNotApprovedAndFailsClosedIfTheHoldCheckThrows() {
        given(post("TEXT", "PUBLISHED", "PUBLIC"));
        when(holds.isAssetBlocked(any())).thenReturn(true);
        assertThat(svc.resolve(ShareContentType.POST, postId, null).approved()).isFalse();
        when(holds.isAssetBlocked(any())).thenThrow(new IllegalStateException("db down"));
        ShareableContent c = svc.resolve(ShareContentType.POST, postId, null);
        assertThat(c.approved()).isFalse();
        assertThat(c.thumbnailUrl()).isNull();
    }

    @Test void deletedAndMissingAndWrongTypeAreUnavailable() {
        given(post("TEXT", "DELETED", "PUBLIC"));
        assertThat(svc.resolve(ShareContentType.POST, postId, null).unavailable()).isEqualTo(Unavailable.REMOVED);
        when(posts.findById(postId)).thenReturn(Optional.empty());
        assertThat(svc.resolve(ShareContentType.POST, postId, null).unavailable()).isEqualTo(Unavailable.NOT_FOUND);
        given(post("REEL", "PUBLISHED", "PUBLIC"));
        assertThat(svc.resolve(ShareContentType.POST, postId, null).found()).as("a reel is not a post").isFalse();
        given(post("TEXT", "PUBLISHED", "PUBLIC"));
        assertThat(svc.resolve(ShareContentType.REEL, postId, null).found()).as("a post is not a reel").isFalse();
    }

    @Test void friendsOnlyIsVisibleToFollowersAndTheAuthorButNeverPublicToAnyone() {
        given(post("TEXT", "PUBLISHED", "FOLLOWERS_ONLY"));
        assertThat(svc.resolve(ShareContentType.POST, postId, stranger).viewerCanSee()).isFalse();
        assertThat(svc.resolve(ShareContentType.POST, postId, null).viewerCanSee()).isFalse();
        assertThat(svc.resolve(ShareContentType.POST, postId, friend).viewerCanSee()).isTrue();
        assertThat(svc.resolve(ShareContentType.POST, postId, authorId).viewerCanSee()).isTrue();
        assertThat(svc.resolve(ShareContentType.POST, postId, friend).publicToAnyone()).isFalse();
        assertThat(svc.resolve(ShareContentType.POST, postId, null).visibility()).isEqualTo(Visibility.FOLLOWERS_ONLY);
    }

    @Test void onlyMeIsInvisibleToEveryoneButTheAuthor() {
        given(post("TEXT", "PUBLISHED", "ONLY_ME"));
        assertThat(svc.resolve(ShareContentType.POST, postId, friend).viewerCanSee()).isFalse();
        assertThat(svc.resolve(ShareContentType.POST, postId, authorId).viewerCanSee()).isTrue();
    }

    @Test void aBlockedViewerCannotSeeEvenPublicContent() {
        given(post("TEXT", "PUBLISHED", "PUBLIC"));
        when(blocks.isBlockedBetween(stranger, authorId)).thenReturn(true);
        assertThat(svc.resolve(ShareContentType.POST, postId, stranger).viewerCanSee()).isFalse();
    }

    @Test void aPrivateAccountIsNeverPublicToAnyoneAndOnlyFollowersSeeIt() {
        given(post("TEXT", "PUBLISHED", "PUBLIC"));
        when(privateAccounts.isPrivate(authorId)).thenReturn(true);
        ShareableContent anon = svc.resolve(ShareContentType.POST, postId, null);
        assertThat(anon.publicToAnyone()).isFalse();
        assertThat(anon.viewerCanSee()).isFalse();
        assertThat(svc.resolve(ShareContentType.POST, postId, friend).viewerCanSee()).isTrue();
        // and when the private-account check itself fails, it fails closed
        when(privateAccounts.isPrivate(authorId)).thenThrow(new IllegalStateException("boom"));
        assertThat(svc.resolve(ShareContentType.POST, postId, null).publicToAnyone()).isFalse();
    }

    @Test void anArchivedReelAndAReelWithSharingOffAreNotPubliclyShareable() {
        given(post("REEL", "PUBLISHED", "PUBLIC"));
        when(reelMeta.one(postId)).thenReturn(Optional.of(new ReelMetaStore.Meta(postId, authorId, null, null, null, "https://cdn.example/cover.jpg",
                false, "EVERYONE", false, false, List.of(), null, null, null)));
        ShareableContent off = svc.resolve(ShareContentType.REEL, postId, stranger);
        assertThat(off.sharingAllowed()).isFalse();
        assertThat(off.publicToAnyone()).isFalse();
        when(reelMeta.one(postId)).thenReturn(Optional.of(new ReelMetaStore.Meta(postId, authorId, null, null, null, null,
                false, "EVERYONE", true, false, List.of(), null, null, java.time.Instant.now())));
        assertThat(svc.resolve(ShareContentType.REEL, postId, stranger).unavailable()).isEqualTo(Unavailable.REMOVED);
    }

    @Test void aReelUsesItsCoverAsTheThumbnail() {
        given(post("REEL", "PUBLISHED", "PUBLIC"));
        when(reelMeta.one(postId)).thenReturn(Optional.of(new ReelMetaStore.Meta(postId, authorId, null, null, null, "https://cdn.example/cover.jpg",
                false, "EVERYONE", true, false, List.of(), null, null, null)));
        assertThat(svc.resolve(ShareContentType.REEL, postId, null).thumbnailUrl()).isEqualTo("https://cdn.example/cover.jpg");
    }

    @Test void anyRepositoryFailureFailsClosed() {
        when(posts.findById(postId)).thenThrow(new IllegalStateException("cassandra down"));
        ShareableContent c = svc.resolve(ShareContentType.POST, postId, authorId);
        assertThat(c.found()).isFalse();
        assertThat(c.available()).isFalse();
        assertThat(c.thumbnailUrl()).isNull();
    }

    @Test void aMalformedIdIsNotFoundNotAnException() {
        assertThat(svc.resolve(ShareContentType.POST, "not-a-uuid", null).unavailable()).isEqualTo(Unavailable.NOT_FOUND);
        assertThat(svc.resolve(ShareContentType.POST, (String) null, null).found()).isFalse();
    }

    @Test void aProfileIsPublicUnlessPrivateOrBlocked() {
        when(users.findByUsernameAndDeletedAtIsNull("aryan")).thenReturn(Optional.of(author));
        assertThat(svc.resolve(ShareContentType.PROFILE, "aryan", null).publicToAnyone()).isTrue();
        assertThat(svc.resolve(ShareContentType.PROFILE, "@aryan", null).found()).isTrue();
        when(privateAccounts.isPrivate(authorId)).thenReturn(true);
        assertThat(svc.resolve(ShareContentType.PROFILE, "aryan", null).publicToAnyone()).isFalse();
        when(privateAccounts.isPrivate(authorId)).thenReturn(false);
        when(blocks.isBlockedBetween(stranger, authorId)).thenReturn(true);
        ShareableContent blocked = svc.resolve(ShareContentType.PROFILE, "aryan", stranger);
        assertThat(blocked.viewerCanSee()).isFalse();
        assertThat(blocked.unavailable()).isEqualTo(Unavailable.BLOCKED);
    }

    @Test void tagsAreValidatedAndNeverNeedAnAuthor() {
        assertThat(svc.resolve(ShareContentType.TAG, "#Fiqh", null).tag()).isEqualTo("fiqh");
        assertThat(svc.resolve(ShareContentType.TAG, "bad tag!", null).found()).isFalse();
        assertThat(svc.resolve(ShareContentType.TAG, "../x", null).found()).isFalse();
    }

    @Test void aRecipientWhoCannotOpenFriendsOnlyContentIsRefused() {
        given(post("TEXT", "PUBLISHED", "FOLLOWERS_ONLY"));
        ShareableContent c = svc.resolve(ShareContentType.POST, postId, authorId);
        assertThat(svc.recipientCanSee(c, friend)).isTrue();
        assertThat(svc.recipientCanSee(c, stranger)).isFalse();
    }

    @Test void captionsAreClippedTo140Characters() {
        PostByIdEntity p = post("TEXT", "PUBLISHED", "PUBLIC");
        p.setTextContent("x".repeat(500));
        given(p);
        assertThat(svc.resolve(ShareContentType.POST, postId, null).caption()).hasSize(ShareableContentService.CAPTION_MAX).endsWith("…");
    }
}

package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import ak.dev.nibras.app.create.job.PublishTargets.Created;
import ak.dev.nibras.app.create.job.PublishTargets.TargetState;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.create.layout.PostLayout;
import ak.dev.nibras.app.create.layout.PostLayoutStore;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import ak.dev.nibras.app.post.enums.StoryLifetime;
import ak.dev.nibras.app.user.service.UserProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The target is created through the EXISTING services (so every hook still runs) and its state is read back honestly. */
class PublishTargetsTest {

    CassandraPostService posts = mock(CassandraPostService.class);
    CassandraStoryService stories = mock(CassandraStoryService.class);
    CassandraHighlightService highlights = mock(CassandraHighlightService.class);
    PostMediaResolver resolver = mock(PostMediaResolver.class);
    PostLayoutStore layoutStore = mock(PostLayoutStore.class);
    PostPublicationGate gate = mock(PostPublicationGate.class);
    UserProfileService profiles = mock(UserProfileService.class);
    ObjectProvider<ak.dev.nibras.app.chat.attachments.ChatAttachmentStore> chat = mock(ObjectProvider.class);
    PublishTargets targets;

    final UUID user = UUID.randomUUID(), a1 = UUID.randomUUID(), a2 = UUID.randomUUID(), postId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        targets = new PublishTargets(posts, stories, highlights, resolver, new LayoutService(new CreateProperties()), layoutStore, gate, profiles, chat,
                new ObjectMapper());
        PostByIdEntity created = new PostByIdEntity();
        created.setId(postId);
        created.setStatus("PUBLISHED");
        when(posts.createPost(any(), any())).thenReturn(created);
    }

    private JobRow job(String kind, String payload, String layout) {
        return new JobRow(UUID.randomUUID(), user, kind, JobState.PROCESSING, null, "k", 0, 0, null, null, null, null, null, kind, null, 0, null, layout, payload,
                null, 0, Instant.now(), Instant.now(), null);
    }

    private ItemRow item(int pos, String kind, UUID asset, int w, int h, String fit) {
        return new ItemRow(UUID.randomUUID(), UUID.randomUUID(), pos, kind, 1000L, 1000, PublishJobModel.I_READY, null, asset, null, null, null, w, h,
                "VIDEO".equals(kind) ? 14_000 : null, fit, 0.4, 0.6, "alt " + pos, 0, null);
    }

    private static final String POST_PAYLOAD = "{\"post\":{\"postType\":null,\"visibility\":\"FOLLOWERS_ONLY\",\"text\":\"hello #tag\",\"topicId\":7,\"locationName\":\"Hewlêr\","
            + "\"locationLat\":36.19,\"locationLng\":44.0,\"soundId\":null,\"audioTrackName\":null}}";

    // ── posts and reels ──────────────────────────────────────────────────────

    @Test
    void aPhotoPostIsCreatedThroughThePostServiceWithTheResolvedUrlsNotTheClients() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("https://cdn/a.webp", "https://cdn/v.mp4"),
                List.of("IMAGE", "VIDEO"), List.of(a1.toString(), a2.toString()), "https://cdn/poster.webp"));
        Created c = targets.create(job("POST", POST_PAYLOAD, "{\"mode\":\"CAROUSEL\",\"frameMode\":\"FIRST\",\"frameRatio\":null,\"version\":1}"),
                List.of(item(0, "IMAGE", a1, 3000, 3750, "FIT"), item(1, "VIDEO", a2, 1080, 1920, "FILL")));

        ArgumentCaptor<CassandraPostService.CreatePostCommand> cmd = ArgumentCaptor.forClass(CassandraPostService.CreatePostCommand.class);
        verify(posts).createPost(cmd.capture(), any());
        CassandraPostService.CreatePostCommand k = cmd.getValue();
        assertThat(k.authorId()).isEqualTo(user);                   // the author is the job's owner, never a body field
        assertThat(k.postType()).isEqualTo("EMBEDDED");
        assertThat(k.visibility()).isEqualTo("FOLLOWERS_ONLY");
        assertThat(k.textContent()).isEqualTo("hello #tag");
        assertThat(k.mediaUrls()).containsExactly("https://cdn/a.webp", "https://cdn/v.mp4");
        assertThat(k.mediaIds()).containsExactly(a1.toString(), a2.toString());
        assertThat(k.thumbnailUrl()).isEqualTo("https://cdn/poster.webp");
        assertThat(k.topicId()).isEqualTo(7);
        assertThat(k.locationName()).isEqualTo("Hewlêr");
        assertThat(c.kind()).isEqualTo("POST");
        assertThat(c.id()).isEqualTo(postId);
        assertThat(c.state()).isEqualTo(TargetState.PUBLISHED);
    }

    @Test
    void theLayoutIsStoredWithTheRealFrameRatioAndEveryItemsChoices() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("u1", "u2"), List.of("IMAGE", "VIDEO"),
                List.of(a1.toString(), a2.toString()), null));
        targets.create(job("POST", POST_PAYLOAD, "{\"mode\":\"CAROUSEL\",\"frameMode\":\"FIRST\",\"frameRatio\":null,\"version\":1}"),
                List.of(item(0, "IMAGE", a1, 3000, 3750, "FIT"), item(1, "VIDEO", a2, 1080, 1920, "FILL")));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(layoutStore).write(eq(postId), json.capture());
        PostLayout.Stored s = PostLayout.parse(json.getValue());
        assertThat(s.layout().mode()).isEqualTo("CAROUSEL");
        assertThat(s.layout().frameRatio()).isEqualTo(0.8);          // the first item's REAL shape (3000 x 3750), not a client hint
        assertThat(s.layout().version()).isEqualTo(1);
        assertThat(s.item(1).fitMode()).isEqualTo("FILL");
        assertThat(s.item(1).focal().x()).isEqualTo(0.4);
        assertThat(s.item(1).altText()).isEqualTo("alt 1");
    }

    @Test
    void aReelIsAlwaysAReel() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("v"), List.of("VIDEO"), List.of(a1.toString()), "p"));
        Created c = targets.create(job("REEL", POST_PAYLOAD.replace("\"postType\":null", "\"postType\":\"TEXT\""), null), List.of(item(0, "VIDEO", a1, 1080, 1920, "FIT")));
        ArgumentCaptor<CassandraPostService.CreatePostCommand> cmd = ArgumentCaptor.forClass(CassandraPostService.CreatePostCommand.class);
        verify(posts).createPost(cmd.capture(), any());
        assertThat(cmd.getValue().postType()).isEqualTo("REEL");          // whatever the body claimed
        assertThat(c.kind()).isEqualTo("REEL");
    }

    @Test
    void aTextPostNeverTouchesTheMediaResolverOrTheLayoutStore() {
        Created c = targets.create(job("POST", POST_PAYLOAD, null), List.of());
        verify(resolver, never()).resolve(any(), any());
        verify(layoutStore, never()).write(any(), anyString());
        ArgumentCaptor<CassandraPostService.CreatePostCommand> cmd = ArgumentCaptor.forClass(CassandraPostService.CreatePostCommand.class);
        verify(posts).createPost(cmd.capture(), any());
        assertThat(cmd.getValue().postType()).isEqualTo("TEXT");
        assertThat(cmd.getValue().mediaUrls()).isNull();
        assertThat(c.state()).isEqualTo(TargetState.PUBLISHED);
    }

    @Test
    void aFailureToStoreTheLayoutNeverFailsThePost() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("u"), List.of("IMAGE"), List.of(a1.toString()), null));
        org.mockito.Mockito.doThrow(new IllegalStateException("cassandra blip")).when(layoutStore).write(any(), anyString());
        Created c = targets.create(job("POST", POST_PAYLOAD, null), List.of(item(0, "IMAGE", a1, 1000, 1000, "FIT")));
        assertThat(c.id()).isEqualTo(postId);          // the post exists; only its display hint is missing, so old behavior applies
    }

    @Test
    void aPostThatIsNotPublishedYetComesBackPendingSoTheJobWaitsInModeration() {
        PostByIdEntity held = new PostByIdEntity();
        held.setId(postId);
        held.setStatus("PENDING_REVIEW");
        when(posts.createPost(any(), any())).thenReturn(held);
        assertThat(targets.create(job("POST", POST_PAYLOAD, null), List.of()).state()).isEqualTo(TargetState.PENDING_REVIEW);
    }

    @Test
    void aPublishedPostStillWaitingOnItsMediaIsPending() {
        when(gate.hasWaits(postId)).thenReturn(true);
        assertThat(targets.create(job("POST", POST_PAYLOAD, null), List.of()).state()).isEqualTo(TargetState.PENDING_REVIEW);
    }

    @Test
    void anUnreadableBodyIsABadRequestNotACrash() {
        assertThatThrownBy(() -> targets.create(job("POST", "{\"post\":{\"topicId\":\"not a number\"}}", null), List.of()))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_ITEMS"));
    }

    // ── stories ──────────────────────────────────────────────────────────────

    @Test
    void aPhotoStoryCarriesTheAuthorsDisplayChoices() {
        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setStoryId(UUID.randomUUID());
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("https://cdn/s.webp"), List.of("IMAGE"), List.of(a1.toString()), null));
        when(stories.createStory(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(story);
        Created c = targets.create(job("STORY", "{\"story\":{\"storyType\":\"IMAGE\",\"visibility\":\"PUBLIC\",\"textContent\":\"hi\",\"lifetimeHours\":16}}", null),
                List.of(item(0, "IMAGE", a1, 1080, 1920, "FILL")));
        verify(stories).createStory(eq(user), eq("IMAGE"), eq("PUBLIC"), eq("https://cdn/s.webp"), any(), eq("hi"), eq(StoryLifetime.H16), eq(a1.toString()),
                eq("FILL"), eq(0.4), eq(0.6), eq("alt 0"), any());
        assertThat(c.kind()).isEqualTo("STORY");
        assertThat(c.id()).isEqualTo(story.getStoryId());
    }

    @Test
    void aTextStoryHasNoMedia() {
        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setStoryId(UUID.randomUUID());
        when(stories.createStory(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(story);
        targets.create(job("STORY", "{\"story\":{\"storyType\":\"TEXT\",\"textContent\":\"words\"}}", null), List.of());
        verify(stories).createStory(eq(user), eq("TEXT"), eq("PUBLIC"), eq(null), eq(null), eq("words"), eq(StoryLifetime.DEFAULT),
                eq(null), eq(null), eq(null), eq(null), eq(null), any());
        verify(resolver, never()).resolve(any(), any());
    }

    @Test
    void aStoryOnlyCarriesAPhotoOrAVideo() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("a.mp3"), List.of("AUDIO"), List.of(a1.toString()), null));
        assertThatThrownBy(() -> targets.create(job("STORY", "{\"story\":{}}", null), List.of(item(0, "IMAGE", a1, 100, 100, "FIT"))))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MEDIA_KIND_NOT_ALLOWED"));
    }

    @Test
    void aStoryIsPublishedWhenItsModerationIsClearAndPendingWhenHeld() {
        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setStoryId(UUID.randomUUID());
        when(stories.createStory(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(story);
        assertThat(targets.create(job("STORY", "{\"story\":{\"storyType\":\"TEXT\",\"textContent\":\"x\"}}", null), List.of()).state()).isEqualTo(TargetState.PUBLISHED);
        story.setModerationStatus("PENDING");
        assertThat(targets.create(job("STORY", "{\"story\":{\"storyType\":\"TEXT\",\"textContent\":\"x\"}}", null), List.of()).state()).isEqualTo(TargetState.PENDING_REVIEW);
        story.setModerationStatus("REJECTED");
        assertThat(targets.create(job("STORY", "{\"story\":{\"storyType\":\"TEXT\",\"textContent\":\"x\"}}", null), List.of()).state()).isEqualTo(TargetState.REJECTED);
    }

    // ── highlights, avatar, cover ────────────────────────────────────────────

    @Test
    void aHighlightGroupsTheNamedStories() {
        UUID s1 = UUID.randomUUID(), s2 = UUID.randomUUID(), hid = UUID.randomUUID();
        HighlightByAuthorEntity h = HighlightByAuthorEntity.builder().highlightId(hid).build();
        when(highlights.listFor(user)).thenReturn(List.of());
        when(highlights.createHighlight(eq(user), eq("Trips"), any(), eq(0), any())).thenReturn(h);
        Created c = targets.create(job("HIGHLIGHT", "{\"highlight\":{\"title\":\" Trips \",\"storyIds\":[\"" + s1 + "\",\"" + s2 + "\"]}}", null), List.of());
        verify(highlights).addStoryToHighlight(hid, s1, user);
        verify(highlights).addStoryToHighlight(hid, s2, user);
        assertThat(c.id()).isEqualTo(hid);
        assertThat(c.state()).isEqualTo(TargetState.PUBLISHED);
    }

    @Test
    void aHighlightNeedsATitle() {
        assertThatThrownBy(() -> targets.create(job("HIGHLIGHT", "{\"highlight\":{\"title\":\"  \"}}", null), List.of())).isInstanceOf(BadRequestException.class);
    }

    @Test
    void anAvatarIsOnePhotoAppliedToTheProfile() {
        when(resolver.resolve(eq(user), any())).thenReturn(new PostMediaResolver.Resolved(List.of("https://cdn/me.webp"), List.of("IMAGE"), List.of(a1.toString()), null));
        targets.create(job("AVATAR", "{}", null), List.of(item(0, "IMAGE", a1, 800, 800, "FIT")));
        verify(profiles).applyProfileImage(user, false, a1, "https://cdn/me.webp", null);
        targets.create(job("COVER", "{}", null), List.of(item(0, "IMAGE", a1, 1600, 900, "FIT")));
        verify(profiles).applyProfileImage(user, true, a1, "https://cdn/me.webp", null);
    }

    @Test
    void anAvatarCannotBeAVideoOrSeveralPhotos() {
        assertThatThrownBy(() -> targets.create(job("AVATAR", "{}", null), List.of(item(0, "VIDEO", a1, 800, 800, "FIT")))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> targets.create(job("AVATAR", "{}", null), List.of(item(0, "IMAGE", a1, 8, 8, "FIT"), item(1, "IMAGE", a2, 8, 8, "FIT"))))
                .isInstanceOf(BadRequestException.class);
        verify(profiles, never()).applyProfileImage(any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    // ── reading the state of a target ────────────────────────────────────────

    private JobRow jobWithTarget(String kind) {
        JobRow j = job(kind, "{}", null);
        return new JobRow(j.id(), user, kind, JobState.MODERATION_PENDING, null, "k", 0, 0, null, null, null, null, null, kind, postId, 0, null, null, "{}", null, 0,
                Instant.now(), Instant.now(), null);
    }

    private void postStatus(String status) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(postId);
        p.setStatus(status);
        when(posts.getById(postId)).thenReturn(p);
    }

    @Test
    void aPostsStatusMapsToTheJobsView() {
        postStatus("PUBLISHED");
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.PUBLISHED);
        postStatus("PENDING_REVIEW");
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.PENDING_REVIEW);
        postStatus("REMOVED");
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.REJECTED);
        postStatus("DELETED");
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.GONE);
        postStatus("SOMETHING_ELSE");
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.PENDING_REVIEW);          // unknown = hidden, never public
    }

    @Test
    void aMissingPostOrAFailedReadIsNeverReadAsPublished() {
        when(posts.getById(postId)).thenReturn(null);
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.GONE);
        when(posts.getById(postId)).thenThrow(new IllegalStateException("cassandra down"));
        assertThat(targets.state(jobWithTarget("POST"))).isEqualTo(TargetState.PENDING_REVIEW);
        assertThat(targets.state(job("POST", "{}", null))).isEqualTo(TargetState.GONE);          // no target at all
    }
}

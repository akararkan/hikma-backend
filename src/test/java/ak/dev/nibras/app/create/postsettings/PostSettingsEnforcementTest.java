package ak.dev.nibras.app.create.postsettings;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.feed.reels.viewer.ReelDownloadService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerException;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.HighlightByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.enums.StoryLifetime;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Where the creator's choices bite: comments off (refused with a stable code, existing ones untouched), the watermarked download
 * (only when allowed and only for someone who may see the post), and the idempotent creates that make a retry after a crash safe.
 */
class PostSettingsEnforcementTest {

    final UUID author = UUID.randomUUID(), viewer = UUID.randomUUID(), postId = UUID.randomUUID();
    PostSettingsService settings = mock(PostSettingsService.class);

    // ── comments off ─────────────────────────────────────────────────────────

    private CassandraCommentService comments() {
        CassandraCommentService s = mock(CassandraCommentService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(s, "postSettings", settings);
        return s;
    }

    @Test
    void aNewCommentIsRefusedWithAStableCodeWhenCommentsAreOff() {
        when(settings.commentsOff(postId)).thenReturn(true);
        assertThatThrownBy(() -> comments().createComment(postId, viewer, "hi", null, null))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("COMMENTS_DISABLED");
                    assertThat(e.getStatus().value()).isEqualTo(403);
                });
    }

    @Test
    void aReplyIsRefusedToo() {
        when(settings.commentsOff(postId)).thenReturn(true);
        CassandraCommentService s = comments();
        CommentLookupRepository lookup = mock(CommentLookupRepository.class);
        UUID target = UUID.randomUUID();
        CommentLookupEntity t = new CommentLookupEntity();
        t.setCommentId(target); t.setPostId(postId); t.setReply(false);
        when(lookup.findById(target)).thenReturn(Optional.of(t));
        ReflectionTestUtils.setField(s, "lookupRepo", lookup);
        assertThatThrownBy(() -> s.replyTo(target, viewer, "hi", null))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("COMMENTS_DISABLED"));
    }

    @Test
    void theAuthorCannotCommentOnAPostWithCommentsOffEither() {
        when(settings.commentsOff(postId)).thenReturn(true);
        assertThatThrownBy(() -> comments().createComment(postId, author, "me too", null, null))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("COMMENTS_DISABLED"));
    }

    @Test
    void aSettingsLookupFailureNeverBlocksCommenting() {
        when(settings.commentsOff(postId)).thenThrow(new RuntimeException("db down"));
        CassandraCommentService s = comments();
        // the check passes (fail-open); the call then proceeds to the rest of createComment, which needs its repositories —
        // reaching a NullPointerException THERE proves the settings check did not refuse
        assertThatThrownBy(() -> s.createComment(postId, viewer, "hi", null, null)).isInstanceOf(NullPointerException.class);
    }

    // ── watermarked download of a plain post ─────────────────────────────────

    private ReelDownloadService downloads(PostByIdEntity post, PrivateAccounts privacy, boolean allowed) {
        PostByIdRepository posts = mock(PostByIdRepository.class);
        when(posts.findById(postId)).thenReturn(Optional.of(post));
        ReelDownloadService d = new ReelDownloadService(mock(ReelEngineService.class), posts, mock(ReelMetaStore.class), null,
                provider(null), provider(null), null, null, provider(null));
        when(settings.allowDownload(postId)).thenReturn(allowed);
        ReflectionTestUtils.setField(d, "postSettings", provider(settings));
        ReflectionTestUtils.setField(d, "privacy", privacy);
        return d;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private PostByIdEntity post(String visibility, String status) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(postId); p.setAuthorId(author); p.setPostType("EMBEDDED"); p.setVisibility(visibility); p.setStatus(status);
        p.setMediaTypes(List.of("VIDEO")); p.setMediaIds(List.of(UUID.randomUUID().toString()));
        return p;
    }

    @Test
    void aViewerCannotDownloadWhenTheCreatorDidNotAllowIt() {
        ReelDownloadService d = downloads(post("PUBLIC", "PUBLISHED"), PrivateAccounts.NONE, false);
        assertThatThrownBy(() -> d.status(viewer, postId))
                .isInstanceOfSatisfying(ReelViewerException.class, e -> assertThat(e.getErrorCode()).isEqualTo("DOWNLOAD_DISABLED"));
    }

    @Test
    void aPostThatIsNotPublishedOrNotPublicIsNotAvailableToADownloader() {
        for (PostByIdEntity p : new PostByIdEntity[]{post("PUBLIC", "PENDING_REVIEW"), post("FOLLOWERS_ONLY", "PUBLISHED"), post("PUBLIC", "REJECTED")}) {
            ReelDownloadService d = downloads(p, PrivateAccounts.NONE, true);
            assertThatThrownBy(() -> d.status(viewer, postId)).as(p.getVisibility() + "/" + p.getStatus())
                    .isInstanceOfSatisfying(ReelViewerException.class, e -> assertThat(e.getErrorCode()).isEqualTo("POST_UNAVAILABLE"));
        }
    }

    @Test
    void aPrivateAccountsPostIsNotAvailableToANonFollowerEvenWhenDownloadsAreAllowed() {
        PrivateAccounts closed = new PrivateAccounts() {
            @Override public boolean isPrivate(UUID userId) { return true; }
            @Override public boolean canSee(UUID v, UUID owner) { return false; }
            @Override public java.util.Set<UUID> hiddenFor(UUID v, java.util.Collection<UUID> owners) { return new java.util.HashSet<>(owners); }
            @Override public java.util.Set<UUID> privateAmong(java.util.Collection<UUID> owners) { return new java.util.HashSet<>(owners); }
        };
        ReelDownloadService d = downloads(post("PUBLIC", "PUBLISHED"), closed, true);
        assertThatThrownBy(() -> d.status(viewer, postId))
                .isInstanceOfSatisfying(ReelViewerException.class, e -> assertThat(e.getErrorCode()).isEqualTo("POST_UNAVAILABLE"));
    }

    @Test
    void anAllowedPublicPostPassesTheGateAndTheOwnerAlwaysDoes() {
        // past the gate the next step needs the media pipeline (not wired here): reaching it means the gate let the call through
        ReelDownloadService allowed = downloads(post("PUBLIC", "PUBLISHED"), PrivateAccounts.NONE, true);
        assertThat(codeOf(() -> allowed.status(viewer, postId))).isNotIn("DOWNLOAD_DISABLED", "POST_UNAVAILABLE");
        ReelDownloadService own = downloads(post("PUBLIC", "PUBLISHED"), PrivateAccounts.NONE, false);
        assertThat(codeOf(() -> own.status(author, postId))).isNotIn("DOWNLOAD_DISABLED", "POST_UNAVAILABLE");
    }

    /** The error code of what the call throws, or a marker when it throws something else (a missing collaborator past the gate). */
    private static String codeOf(Runnable call) {
        try { call.run(); return "NO_ERROR"; }
        catch (ReelViewerException e) { return e.getErrorCode(); }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    // ── idempotent creates (the crash window) ────────────────────────────────

    @Test
    void anExistingPostWithTheJobsIdIsAdoptedNotCreatedTwice() {
        CassandraPostService s = mock(CassandraPostService.class, CALLS_REAL_METHODS);
        PostByIdRepository byId = mock(PostByIdRepository.class);
        PostByAuthorRepository byAuthor = mock(PostByAuthorRepository.class);
        Instant firstCreatedAt = Instant.parse("2026-12-20T10:00:00Z");
        PostByIdEntity prior = post("PUBLIC", "PUBLISHED");
        prior.setCreatedAt(firstCreatedAt); prior.setTextContent("hello");
        when(byId.findById(postId)).thenReturn(Optional.of(prior));
        ReflectionTestUtils.setField(s, "postByIdRepo", byId);
        ReflectionTestUtils.setField(s, "postByAuthorRepo", byAuthor);
        ReflectionTestUtils.setField(s, "postTopicIndex", mock(ak.dev.nibras.app.post.cassandra.service.PostTopicIndex.class));

        PostByIdEntity out = s.createPost(new CassandraPostService.CreatePostCommand(author, "EMBEDDED", "PUBLIC", "hello", null, null,
                null, null, null, null, null, null, null, null, null, null, null), postId);

        assertThat(out).isSameAs(prior);
        verify(byId, never()).save(any());                                   // the canonical row is not written again
        verify(byAuthor, times(1)).save(any(PostByAuthorEntity.class));      // the feed row is re-written as an upsert...
        var saved = org.mockito.ArgumentCaptor.forClass(PostByAuthorEntity.class);
        verify(byAuthor).save(saved.capture());
        assertThat(saved.getValue().getCreatedAt()).isEqualTo(firstCreatedAt);    // ...with the post's OWN time, so no second row
    }

    @Test
    void anExistingStoryWithTheJobsIdIsAdoptedAndAHalfWrittenOneIsCompleted() {
        CassandraStoryService s = mock(CassandraStoryService.class, CALLS_REAL_METHODS);
        StoryLookupRepository lookup = mock(StoryLookupRepository.class);
        StoryByAuthorRepository rows = mock(StoryByAuthorRepository.class);
        CassandraOperations ops = mock(CassandraOperations.class);
        ReflectionTestUtils.setField(s, "storyLookupRepo", lookup);
        ReflectionTestUtils.setField(s, "storyRepo", rows);
        ReflectionTestUtils.setField(s, "cassandraOps", ops);
        UUID storyId = UUID.randomUUID();

        // 1. the lookup row exists: the story is adopted and nothing is written
        StoryLookupEntity meta = StoryLookupEntity.builder().storyId(storyId).authorId(author).createdAt(Instant.parse("2026-12-20T10:00:00Z"))
                .visibility("PUBLIC").expiresAt(Instant.parse("2026-12-21T10:00:00Z")).build();
        when(lookup.findById(storyId)).thenReturn(Optional.of(meta));
        StoryByAuthorEntity adopted = s.createStory(author, "TEXT", "PUBLIC", null, null, "x", StoryLifetime.DEFAULT, null, null, null, null, null, storyId);
        assertThat(adopted.getStoryId()).isEqualTo(storyId);
        verify(ops, never()).insert(any(Object.class), any(org.springframework.data.cassandra.core.InsertOptions.class));

        // 2. the author row exists but the lookup row does not (the crash fell between the two writes): the lookup is completed
        when(lookup.findById(storyId)).thenReturn(Optional.empty());
        StoryByAuthorEntity half = StoryByAuthorEntity.builder().authorId(author).createdAt(Instant.parse("2026-12-20T10:00:00Z")).storyId(storyId)
                .visibility("PUBLIC").expiresAt(Instant.parse("2026-12-21T10:00:00Z")).build();
        when(rows.activeStories(author)).thenReturn(List.of(half));
        StoryByAuthorEntity completed = s.createStory(author, "TEXT", "PUBLIC", null, null, "x", StoryLifetime.DEFAULT, null, null, null, null, null, storyId);
        assertThat(completed).isSameAs(half);
        verify(ops, times(1)).insert(any(StoryLookupEntity.class), any(org.springframework.data.cassandra.core.InsertOptions.class));
    }

    @Test
    void anExistingHighlightWithTheJobsIdIsReturnedNotCreatedTwice() {
        CassandraHighlightService s = mock(CassandraHighlightService.class, CALLS_REAL_METHODS);
        HighlightByAuthorRepository repo = mock(HighlightByAuthorRepository.class);
        ReflectionTestUtils.setField(s, "highlightRepo", repo);
        UUID id = UUID.randomUUID();
        HighlightByAuthorEntity existing = HighlightByAuthorEntity.builder().authorId(author).highlightId(id).title("Trips").build();
        when(repo.listFor(author)).thenReturn(List.of(existing));
        assertThat(s.createHighlight(author, "Trips", null, 0, id)).isSameAs(existing);
        verify(repo, never()).save(any());
    }
}

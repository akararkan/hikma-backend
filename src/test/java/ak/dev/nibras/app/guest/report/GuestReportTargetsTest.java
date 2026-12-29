package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.guest.api.GuestDtos.PostCard;
import ak.dev.nibras.app.guest.api.GuestNotFoundException;
import ak.dev.nibras.app.guest.api.GuestPublicService;
import ak.dev.nibras.app.guest.api.GuestQueries;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

/** A public report resolves its target only through the guest rules; everything else is "no target" (the endpoint then stores nothing). */
class GuestReportTargetsTest {

    GuestPublicService svc = mock(GuestPublicService.class);
    GuestQueries q = mock(GuestQueries.class);
    CommentLookupRepository lookup = mock(CommentLookupRepository.class);
    CommentByPostRepository byPost = mock(CommentByPostRepository.class);
    GuestReportTargets t;

    @BeforeEach
    void setUp() {
        t = new GuestReportTargets(svc, q, lookup, byPost);
    }

    PostCard card(String kind) {
        return new PostCard(UUID.randomUUID().toString(), kind, null, null, 0, 0, "2026-01-01T00:00:00Z", true, java.util.List.of(), java.util.List.of(), null);
    }

    @Test
    void postAndReelMustBeGuestVisibleAndOfTheRightKind() {
        UUID id = UUID.randomUUID();
        when(svc.post(id.toString())).thenReturn(card("reel"));
        assertThat(t.resolve(PublicReportRequest.Kind.REEL, id.toString())).contains(new GuestReportTargets.Target(ReportTargetType.POST, id));
        assertThat(t.resolve(PublicReportRequest.Kind.POST, id.toString())).isPresent();           // a reel is a post too
        when(svc.post(id.toString())).thenReturn(card("post"));
        assertThat(t.resolve(PublicReportRequest.Kind.REEL, id.toString())).isEmpty();
        when(svc.post(id.toString())).thenThrow(new GuestNotFoundException());
        assertThat(t.resolve(PublicReportRequest.Kind.POST, id.toString())).isEmpty();
        assertThat(t.resolve(PublicReportRequest.Kind.POST, "not-a-uuid")).isEmpty();
    }

    @Test
    void profileResolvesThroughGuestUsersOnly() {
        UUID u = UUID.randomUUID();
        when(svc.profileId("someone")).thenReturn(u);
        when(svc.profileId("hidden")).thenThrow(new GuestNotFoundException());
        assertThat(t.resolve(PublicReportRequest.Kind.PROFILE, "someone")).contains(new GuestReportTargets.Target(ReportTargetType.USER, u));
        assertThat(t.resolve(PublicReportRequest.Kind.PROFILE, "hidden")).isEmpty();
    }

    @Test
    void commentMustBeAVisibleTopLevelCommentOfAVisiblePostByAVisibleAuthor() {
        UUID cid = UUID.randomUUID(), post = UUID.randomUUID(), author = UUID.randomUUID();
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        CommentLookupEntity meta = mock(CommentLookupEntity.class);
        when(meta.getPostId()).thenReturn(post);
        when(meta.getAuthorId()).thenReturn(author);
        when(meta.getCreatedAt()).thenReturn(at);
        when(meta.getReply()).thenReturn(false);
        when(lookup.findById(cid)).thenReturn(Optional.of(meta));
        when(svc.post(post.toString())).thenReturn(card("post"));
        when(q.authors(any())).thenReturn(Map.of(author, new GuestQueries.AuthorRow(author, "a", "A", null, false)));
        CommentByPostEntity row = mock(CommentByPostEntity.class);
        when(row.getDeleted()).thenReturn(false);
        when(row.getModerationStatus()).thenReturn(null);
        when(row.getTextContent()).thenReturn("hello");
        when(byPost.findRow(post, at, cid)).thenReturn(Optional.of(row));
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).contains(new GuestReportTargets.Target(ReportTargetType.COMMENT, cid));

        when(row.getDeleted()).thenReturn(true);
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("deleted").isEmpty();
        when(row.getDeleted()).thenReturn(null);
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("unknown flag fails closed").isEmpty();
        when(row.getDeleted()).thenReturn(false);
        when(row.getModerationStatus()).thenReturn("REJECTED");
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("moderation").isEmpty();
        when(row.getModerationStatus()).thenReturn("APPROVED");
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).isPresent();
        when(meta.getReply()).thenReturn(true);
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("replies are not shown to guests").isEmpty();
        when(meta.getReply()).thenReturn(false);
        when(q.authors(any())).thenReturn(Map.of());
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("author not public").isEmpty();
        when(q.authors(any())).thenReturn(Map.of(author, new GuestQueries.AuthorRow(author, "a", "A", null, false)));
        when(svc.post(post.toString())).thenThrow(new GuestNotFoundException());
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("post hidden").isEmpty();
        when(lookup.findById(cid)).thenReturn(Optional.empty());
        assertThat(t.resolve(PublicReportRequest.Kind.COMMENT, cid.toString())).as("unknown comment").isEmpty();
        verify(lookup, never()).save(any());
    }
}

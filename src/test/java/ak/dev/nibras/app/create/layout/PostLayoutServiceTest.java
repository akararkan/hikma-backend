package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobDtos.Focal;
import ak.dev.nibras.app.create.layout.PostLayoutService.ItemPatch;
import ak.dev.nibras.app.create.layout.PostLayoutService.LayoutPatch;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Editing how a published post is framed: owner only, validated against the real sizes, version bumped, no re-review. */
class PostLayoutServiceTest {

    CassandraPostService posts = mock(CassandraPostService.class);
    PostHydrator hydrator = mock(PostHydrator.class);
    MediaVariantHydrator variants = mock(MediaVariantHydrator.class);
    PostLayoutStore store = mock(PostLayoutStore.class);
    CreateProperties props = new CreateProperties();
    PostLayoutService svc;

    final UUID owner = UUID.randomUUID(), postId = UUID.randomUUID();
    final UUID a1 = UUID.randomUUID(), a2 = UUID.randomUUID(), a3 = UUID.randomUUID();
    PostByIdEntity post;

    @BeforeEach
    void setUp() {
        svc = new PostLayoutService(posts, hydrator, variants, new LayoutService(props), store, props);
        post = new PostByIdEntity();
        post.setId(postId);
        post.setAuthorId(owner);
        post.setStatus("PUBLISHED");
        post.setMediaUrls(List.of("u1", "u2", "u3"));
        post.setMediaTypes(List.of("IMAGE", "IMAGE", "IMAGE"));
        post.setMediaIds(List.of(a1.toString(), a2.toString(), a3.toString()));
        when(posts.getById(postId)).thenReturn(post);
        when(variants.load(any())).thenReturn(Map.of(
                a1, new VariantSet(Map.of(), false, 800, 1000, null, null, false, null, null),
                a2, new VariantSet(Map.of(), false, 1000, 1000, null, null, false, null, null),
                a3, new VariantSet(Map.of(), false, 1920, 1080, null, null, false, null, null)));
    }

    @Test
    void theOwnerCanChangeTheFrameModeAndTheRatioIsResolvedByTheServer() {
        svc.edit(owner, postId, new LayoutPatch(null, "SQUARE", null));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(store).write(eq(postId), json.capture());
        PostLayout.Stored s = PostLayout.parse(json.getValue());
        assertThat(s.layout().frameMode()).isEqualTo("SQUARE");
        assertThat(s.layout().frameRatio()).isEqualTo(1.0);
        assertThat(s.layout().mode()).isEqualTo("CAROUSEL");
        assertThat(s.layout().version()).isEqualTo(1);
    }

    @Test
    void everyEditBumpsTheVersionAndKeepsWhatWasNotMentioned() {
        post.setLayoutJson(PostLayout.toJson(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 4), List.of(
                new PostLayout.ItemLayout("FILL", 0.3, 0.7, "first"), new PostLayout.ItemLayout("FIT", 0.5, 0.5, null),
                new PostLayout.ItemLayout("FIT", 0.5, 0.5, "third"))));
        svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(1, "FILL", new Focal(0.1, 0.9), "second"))));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(store).write(eq(postId), json.capture());
        PostLayout.Stored s = PostLayout.parse(json.getValue());
        assertThat(s.layout().version()).isEqualTo(5);
        assertThat(s.item(0).fitMode()).isEqualTo("FILL");
        assertThat(s.item(0).altText()).isEqualTo("first");
        assertThat(s.item(1).fitMode()).isEqualTo("FILL");
        assertThat(s.item(1).focal().x()).isEqualTo(0.1);
        assertThat(s.item(1).altText()).isEqualTo("second");
        assertThat(s.item(2).altText()).isEqualTo("third");
    }

    @Test
    void theTileArrangementIsStoredAndKeptUntilChanged() {
        svc.edit(owner, postId, new LayoutPatch("GRID", null, null, "ROWS"));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(store).write(eq(postId), json.capture());
        PostLayout.Stored first = PostLayout.parse(json.getValue());
        assertThat(first.layout().mode()).isEqualTo("GRID");
        assertThat(first.layout().arrangement()).isEqualTo("ROWS");

        // A later edit that does not mention it keeps it; AUTO clears it.
        post.setLayoutJson(json.getValue());
        svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(0, "FILL", null, null))));
        verify(store, org.mockito.Mockito.times(2)).write(eq(postId), json.capture());
        assertThat(PostLayout.parse(json.getValue()).layout().arrangement()).isEqualTo("ROWS");
        post.setLayoutJson(json.getValue());
        svc.edit(owner, postId, new LayoutPatch(null, null, null, "AUTO"));
        verify(store, org.mockito.Mockito.times(3)).write(eq(postId), json.capture());
        assertThat(PostLayout.parse(json.getValue()).layout().arrangement()).isNull();
    }

    @Test
    void anUnknownArrangementIsRefused() {
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch("GRID", null, null, "DIAGONAL"))).isInstanceOf(BadRequestException.class);
    }

    @Test
    void aPostFromBeforeTheCreateFlowCanGetALayoutForTheFirstTime() {
        post.setLayoutJson(null);
        svc.edit(owner, postId, new LayoutPatch("GRID", null, null));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(store).write(eq(postId), json.capture());
        assertThat(PostLayout.parse(json.getValue()).layout().mode()).isEqualTo("GRID");
        assertThat(PostLayout.parse(json.getValue()).layout().version()).isEqualTo(1);
    }

    @Test
    void someoneElsesPostIsAPlain404AndNothingIsWritten() {
        assertThatThrownBy(() -> svc.edit(UUID.randomUUID(), postId, new LayoutPatch(null, "SQUARE", null)))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("POST_NOT_FOUND"));
        verify(store, never()).write(any(), any());
    }

    @Test
    void aRemovedOrMissingPostIsNotEditable() {
        post.setStatus("REMOVED");
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, "SQUARE", null))).isInstanceOf(AppException.class);
        when(posts.getById(postId)).thenReturn(null);
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, "SQUARE", null))).isInstanceOf(AppException.class);
    }

    @Test
    void aPostWithoutMediaHasNothingToLayOut() {
        post.setMediaUrls(List.of());
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, "SQUARE", null)))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LAYOUT_INVALID"));
    }

    @Test
    void invalidChoicesAreRefusedAndNeverStored() {
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch("MOSAIC", null, null))).isInstanceOf(BadRequestException.class);          // 3 items
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, "BIG", null))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(9, "FIT", null, null))))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(0, "SIDEWAYS", null, null))))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(0, null, new Focal(1.5, 0.5), null))))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.edit(owner, postId, new LayoutPatch(null, null, List.of(new ItemPatch(0, null, null, "x".repeat(1001)))))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.edit(owner, postId, null)).isInstanceOf(BadRequestException.class);
        verify(store, never()).write(any(), any());
    }

    @Test
    void theEditDoesNotTouchTheMediaOrTheModerationStatus() {
        svc.edit(owner, postId, new LayoutPatch(null, "LANDSCAPE", null));
        // only the layout column is written; the post itself is never saved back, so a concurrent moderation decision cannot be undone
        verify(store).write(eq(postId), any());
        verify(posts, never()).createPost(any());
        verify(posts, never()).editPost(any(), any(), any());
        assertThat(post.getStatus()).isEqualTo("PUBLISHED");
    }
}

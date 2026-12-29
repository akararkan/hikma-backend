package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelDtos.EventsAck;
import ak.dev.nibras.app.feed.reels.ReelDtos.ReelEvent;
import ak.dev.nibras.app.feed.reels.ReelEventService;
import ak.dev.nibras.app.feed.reels.ReelStore;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ViewerEvent;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ViewerEvents;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.user.entity.User;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Share previews only for public, approved, live reels (spec §7.2, §12 security); batched viewer events (§9.3). */
@SuppressWarnings("unchecked")
class ReelSharePageAndEventsTest {

    final UUID reel = UUID.randomUUID(), author = UUID.randomUUID();
    PostByIdRepository posts = mock(PostByIdRepository.class);
    ReelMetaStore meta = mock(ReelMetaStore.class);
    ObjectProvider<ReelStore> rs = mock(ObjectProvider.class);
    ObjectProvider<MediaHoldService> holds = mock(ObjectProvider.class);
    ReelSharePageController page;
    PostByIdEntity post;

    @BeforeEach
    void setUp() {
        page = new ReelSharePageController(posts, meta, new ReelViewerProperties(), rs, holds);
        post = new PostByIdEntity();
        post.setId(reel); post.setAuthorId(author); post.setPostType("REEL"); post.setStatus("PUBLISHED");
        post.setVisibility("PUBLIC"); post.setTextContent("A <b>caption</b> ‮evil"); post.setThumbnailUrl("https://cdn/p.jpg");
        when(posts.findById(reel)).thenReturn(Optional.of(post));
        when(meta.one(reel)).thenReturn(Optional.empty());
        when(meta.people(anyCollection())).thenReturn(Map.of(author, new ReelMetaStore.Person(author, "sara.k", "Sara", null, true, false, true)));
    }

    @Test
    void aPublicApprovedReelGetsEscapedPreviewTags() {
        ResponseEntity<String> r = page.page(reel.toString());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).contains("og:title", "@sara.k on Nibras", "og:image", "https://cdn/p.jpg",
                "ikamobileapp://reels/" + reel, "/reels/" + reel);
        assertThat(r.getBody()).doesNotContain("<b>caption</b>").doesNotContain("‮");
    }

    @Test
    void anythingNotPublicGetsTheNeutralPageWithNoMetadata() {
        for (Runnable hide : List.<Runnable>of(
                () -> post.setVisibility("FOLLOWERS_ONLY"),
                () -> post.setStatus("PENDING_REVIEW"),
                () -> post.setStatus("REJECTED"),
                () -> post.setStatus("DELETED"),
                () -> post.setPostType("POST"))) {
            setUp();
            hide.run();
            ResponseEntity<String> r = page.page(reel.toString());
            assertThat(r.getStatusCode().value()).isEqualTo(404);
            assertThat(r.getBody()).contains("This reel isn't available").doesNotContain("og:").doesNotContain("sara.k")
                    .doesNotContain("caption");
        }
        setUp();
        when(meta.people(anyCollection())).thenReturn(Map.of(author, new ReelMetaStore.Person(author, "sara.k", "Sara", null, false, true, true)));
        assertThat(page.page(reel.toString()).getStatusCode().value()).isEqualTo(404);       // private (locked) account
        setUp();
        when(meta.people(anyCollection())).thenReturn(Map.of(author, new ReelMetaStore.Person(author, "sara.k", "Sara", null, false, false, false)));
        assertThat(page.page(reel.toString()).getStatusCode().value()).isEqualTo(404);       // suspended / deleted author
        setUp();
        when(meta.one(reel)).thenReturn(Optional.of(new ReelMetaStore.Meta(reel, author, Instant.now(), null, null, null,
                false, "EVERYONE", true, false, List.of(), null, null, Instant.now())));
        assertThat(page.page(reel.toString()).getStatusCode().value()).isEqualTo(404);       // archived
        assertThat(page.page("not-a-uuid").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void mediaStillHeldByModerationIsNeverPreviewed() {
        UUID asset = UUID.randomUUID();
        post.setMediaIds(List.of(asset.toString())); post.setMediaTypes(List.of("VIDEO"));
        MediaHoldService h = mock(MediaHoldService.class);
        when(holds.getIfAvailable()).thenReturn(h);
        when(h.isAssetBlocked(asset)).thenReturn(true);
        assertThat(page.page(reel.toString()).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void eventsAreBatchedPerReelAndUiEventsNeverReachTheEngine() {
        ReelEventService engine = mock(ReelEventService.class);
        when(engine.accept(any(), any(), anyList())).thenAnswer(i -> new EventsAck(((List<?>) i.getArgument(2)).size(), 0, 0));
        ReelViewerController c = new ReelViewerController(mock(ReelViewerService.class), engine, mock(RateLimiter.class),
                new ReelViewerProperties(), new SimpleMeterRegistry());
        User u = mock(User.class);
        UUID me = UUID.randomUUID(), r1 = UUID.randomUUID(), r2 = UUID.randomUUID();
        when(u.getId()).thenReturn(me);
        ViewerEvents body = new ViewerEvents(List.of(
                new ViewerEvent("a", "view_start", r1, "s", null, null, null, null, 420, null, 0),
                new ViewerEvent("b", "like", r1, "s", null, null, null, null, null, null, 0),
                new ViewerEvent("c", "pause", r1, "s", null, null, null, null, null, null, 0),
                new ViewerEvent("d", "view_end", r2, "s", null, 5000, 10000, 0, null, null, 1),
                new ViewerEvent("e", "bogus", r2, "s", null, null, null, null, null, null, 1)));
        EventsAck ack = c.events(body, u).getBody();
        assertThat(ack.accepted()).isEqualTo(4);          // 3 engine events + 1 UI metric
        assertThat(ack.ignored()).isEqualTo(1);
        verify(engine).accept(eq(me), eq(r1), argThat((List<ReelEvent> l) -> l.size() == 2));
        verify(engine).accept(eq(me), eq(r2), argThat((List<ReelEvent> l) -> l.size() == 1 && l.get(0).type().equals("reel_view_end")));
    }
}

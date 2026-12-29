package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.realtime.PostRealtimeEvent;
import ak.dev.nibras.app.post.realtime.PostRealtimeEventType;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * deletePost: open viewers learn of the delete over the post's realtime channel (the reel pager drops the reel on
 * POST_DELETED), and a deleted reel gives back its pin slot. Both are best-effort and never fail the delete.
 */
class CassandraPostServiceDeleteTest {

    final UUID postId = UUID.randomUUID(), author = UUID.randomUUID();
    CassandraPostService service;
    PostByIdRepository byId = mock(PostByIdRepository.class);
    PostRealtimePublisher realtime = mock(PostRealtimePublisher.class);
    ReelMetaStore reelMeta = mock(ReelMetaStore.class);
    PostByIdEntity post;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        service = mock(CassandraPostService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "postByIdRepo", byId);
        ReflectionTestUtils.setField(service, "postByAuthorRepo", mock(PostByAuthorRepository.class));
        ReflectionTestUtils.setField(service, "postTopicIndex", mock(PostTopicIndex.class));
        ReflectionTestUtils.setField(service, "feedSignals", mock(FeedSignals.class));
        ReflectionTestUtils.setField(service, "postSearchService", mock(PostSearchService.class));
        ReflectionTestUtils.setField(service, "taskExecutor", mock(ThreadPoolTaskExecutor.class));
        ReflectionTestUtils.setField(service, "realtimePublisher", realtime);
        ObjectProvider<ReelMetaStore> provider = mock(ObjectProvider.class);
        doAnswer(i -> { ((Consumer<ReelMetaStore>) i.getArgument(0)).accept(reelMeta); return null; }).when(provider).ifAvailable(any());
        ReflectionTestUtils.setField(service, "reelMeta", provider);
        post = PostByIdEntity.builder().id(postId).authorId(author).status("PUBLISHED").postType("REEL")
                .createdAt(Instant.now()).build();
        when(byId.findById(postId)).thenReturn(Optional.of(post));
    }

    @Test
    void aDeleteIsBroadcastAsPostDeleted() {
        assertTrue(service.deletePost(postId));
        assertEquals(CassandraPostService.DELETED, post.getStatus());
        ArgumentCaptor<PostRealtimeEvent> evt = ArgumentCaptor.forClass(PostRealtimeEvent.class);
        verify(realtime).publish(eq(postId), evt.capture());
        assertEquals(PostRealtimeEventType.POST_DELETED, evt.getValue().getEventType());
        assertEquals(postId, evt.getValue().getPostId());
    }

    @Test
    void aDeletedReelGivesBackItsPinSlot() {
        when(reelMeta.one(postId)).thenReturn(Optional.of(new ReelMetaStore.Meta(postId, author, null, null, null, null,
                false, "EVERYONE", true, false, List.of(), null, Instant.now(), null)));
        service.deletePost(postId);
        verify(reelMeta).setPinned(postId, author, false);
    }

    @Test
    void anUnpinnedReelOrAPlainPostIsLeftAlone() {
        when(reelMeta.one(postId)).thenReturn(Optional.of(ReelMetaStore.Meta.defaults(postId, author)));
        service.deletePost(postId);
        post.setPostType("TEXT");
        service.deletePost(postId);
        verify(reelMeta, never()).setPinned(any(), any(), anyBoolean());
        verify(reelMeta, times(1)).one(postId);                          // only the reel was looked up
    }

    @Test
    void aBroadcastOrUnpinFailureNeverFailsTheDelete() {
        when(reelMeta.one(postId)).thenThrow(new IllegalStateException("postgres down"));
        doThrow(new IllegalStateException("redis down")).when(realtime).publish(any(), any());
        assertTrue(service.deletePost(postId));
        assertEquals(CassandraPostService.DELETED, post.getStatus());
    }
}

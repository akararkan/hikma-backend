package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.post.cassandra.entity.DeletedPostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.DeletedPostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraHashtagService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.PostTopicIndex;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A fake world for the edit / delete / restore tests: one real {@link CassandraPostService} (a CALLS_REAL_METHODS mock, as the other
 * post service tests do) over an in-memory {@code posts_by_id} table. {@link PostLwt} is faked faithfully: the write only applies when
 * the stored version and status are the expected ones, which is what makes the race tests meaningful. Rows handed out are COPIES, like a
 * real read.
 */
final class PostWorld {

    final UUID author = UUID.randomUUID();
    final UUID other = UUID.randomUUID();
    final Map<UUID, PostByIdEntity> rows = new LinkedHashMap<>();
    final List<DeletedPostByAuthorEntity> trash = new ArrayList<>();

    final CassandraPostService service = mock(CassandraPostService.class, CALLS_REAL_METHODS);
    final PostByIdRepository byId = mock(PostByIdRepository.class);
    final PostByAuthorRepository byAuthor = mock(PostByAuthorRepository.class);
    final ReelsByDayRepository reelsByDay = mock(ReelsByDayRepository.class);
    final PostLwt lwt = mock(PostLwt.class);
    final DeletedPostByAuthorRepository deletedIndex = mock(DeletedPostByAuthorRepository.class);
    final PostPurgeQueue queue = mock(PostPurgeQueue.class);
    final PostPurgeService purger = mock(PostPurgeService.class);
    final PostActionAudit audit = mock(PostActionAudit.class);
    final PostLifecycleEvents events = mock(PostLifecycleEvents.class);
    final OwnedAssets ownedAssets = mock(OwnedAssets.class);
    final ContentModerationService moderation = mock(ContentModerationService.class);
    final CassandraHashtagService hashtags = mock(CassandraHashtagService.class);
    final PostSearchService search = mock(PostSearchService.class);
    final PostTopicIndex topics = mock(PostTopicIndex.class);
    final FeedSignals feedSignals = mock(FeedSignals.class);
    final MediaIngestService mediaIngest = mock(MediaIngestService.class);
    final ReelMetaStore reelMeta = mock(ReelMetaStore.class);
    /** When set, the next conditional write finds the row changed by "somebody else" first: the hook runs, then the write loses. */
    Consumer<PostByIdEntity> raceBeforeNextWrite;
    /** When set, runs once right after the next conditional write was applied (somebody acts in the gap before the follow-up steps). */
    Consumer<PostByIdEntity> afterNextWrite;
    int lwtCalls;

    @SuppressWarnings("unchecked")
    PostWorld() {
        when(byId.findById(any(UUID.class))).thenAnswer(i -> Optional.ofNullable(copy(rows.get((UUID) i.getArgument(0)))));
        when(lwt.update(any(), any(), any(), any())).thenAnswer(i -> {
            lwtCalls++;
            UUID id = i.getArgument(0);
            Long expectedVersion = i.getArgument(1);
            String expectedStatus = i.getArgument(2);
            Map<String, Object> set = i.getArgument(3);
            PostByIdEntity stored = rows.get(id);
            if (raceBeforeNextWrite != null) {
                Consumer<PostByIdEntity> hook = raceBeforeNextWrite;
                raceBeforeNextWrite = null;
                hook.accept(stored);
            }
            if (stored == null) return false;
            long have = stored.getVersion() == null ? 0 : stored.getVersion();
            long want = expectedVersion == null ? 0 : expectedVersion;
            boolean statusOk = expectedStatus == null ? stored.getStatus() == null : expectedStatus.equals(stored.getStatus());
            if (have != want || !statusOk) return false;
            PostLwt.applyTo(stored, set);
            if (afterNextWrite != null) { Consumer<PostByIdEntity> hook = afterNextWrite; afterNextWrite = null; hook.accept(stored); }
            return true;
        });
        when(lwt.scrub(any(), any())).thenAnswer(i -> {
            PostByIdEntity stored = rows.get((UUID) i.getArgument(0));
            if (stored == null || !"DELETED".equals(stored.getStatus())) return false;       // IF status = 'DELETED'
            PostLwt.applyTo(stored, PostLwt.scrubSet(i.getArgument(1)));
            return true;
        });
        when(moderation.submitOrThrow(any())).thenReturn(ModerationOutcome.passthrough("DISABLED"));
        when(deletedIndex.save(any())).thenAnswer(i -> { trash.add(i.getArgument(0)); return i.getArgument(0); });
        ObjectProvider<ReelMetaStore> provider = mock(ObjectProvider.class);
        doAnswer(i -> { ((Consumer<ReelMetaStore>) i.getArgument(0)).accept(reelMeta); return null; }).when(provider).ifAvailable(any());

        ReflectionTestUtils.setField(service, "postByIdRepo", byId);
        ReflectionTestUtils.setField(service, "postByAuthorRepo", byAuthor);
        ReflectionTestUtils.setField(service, "reelsByDayRepo", reelsByDay);
        ReflectionTestUtils.setField(service, "postLwt", lwt);
        ReflectionTestUtils.setField(service, "deletedIndex", deletedIndex);
        ReflectionTestUtils.setField(service, "purgeQueue", queue);
        ReflectionTestUtils.setField(service, "purger", purger);
        ReflectionTestUtils.setField(service, "audit", audit);
        ReflectionTestUtils.setField(service, "lifecycleEvents", events);
        ReflectionTestUtils.setField(service, "ownedAssets", ownedAssets);
        ReflectionTestUtils.setField(service, "contentModeration", moderation);
        ReflectionTestUtils.setField(service, "hashtagService", hashtags);
        ReflectionTestUtils.setField(service, "postSearchService", search);
        ReflectionTestUtils.setField(service, "postTopicIndex", topics);
        ReflectionTestUtils.setField(service, "feedSignals", feedSignals);
        ReflectionTestUtils.setField(service, "mediaIngest", mediaIngest);
        ReflectionTestUtils.setField(service, "reelMeta", provider);
        ReflectionTestUtils.setField(service, "retentionDays", 30);
        ReflectionTestUtils.setField(service, "maxTextLength", 10_000);
    }

    PostByIdEntity add(String type, String status, String text) {
        PostByIdEntity p = PostByIdEntity.builder().id(UUID.randomUUID()).authorId(author).postType(type).status(status)
                .visibility("PUBLIC").textContent(text).createdAt(Instant.parse("2026-12-01T10:00:00Z")).build();
        rows.put(p.getId(), p);
        return p;
    }

    PostByIdEntity text(String text) { return add("TEXT", "PUBLISHED", text); }

    PostByIdEntity album(String... urls) {
        PostByIdEntity p = add("EMBEDDED", "PUBLISHED", "an album");
        List<String> ids = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (String ignored : urls) { ids.add(UUID.randomUUID().toString()); types.add("IMAGE"); }
        p.setMediaUrls(new ArrayList<>(List.of(urls)));
        p.setMediaIds(ids);
        p.setMediaTypes(types);
        return p;
    }

    /** What is stored right now (not a copy). */
    PostByIdEntity row(UUID id) { return rows.get(id); }

    static PostByIdEntity copy(PostByIdEntity p) {
        if (p == null) return null;
        PostByIdEntity c = new PostByIdEntity();
        BeanUtils.copyProperties(p, c);
        return c;
    }

    CassandraPostService.EditPostCommand text(String newText, Long expectedVersion) {
        return new CassandraPostService.EditPostCommand(newText, null, null, null, null, null, null, null, null, null, expectedVersion);
    }

}

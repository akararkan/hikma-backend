package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.post.cassandra.entity.CloseFriendEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.CloseFriendRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.EntityWriteResult;
import org.springframework.data.cassandra.core.InsertOptions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LIVE verification against the LOCAL Cassandra (docs/stories/STORY_PLAYBACK.md): the new tables, their TTLs, the lightweight-
 * transaction seen insert, the multi-partition {@code IN} queries the tray relies on, and the PATCH that rewrites a story's
 * audience while keeping its lifetime — none of which a mock can prove. Every row it writes belongs to throwaway ids and is
 * deleted at the end. Runs only with {@code -Dlive.cassandra=true} (and the app's {@code .env} sourced):
 *
 * <pre>set -a; source .env; set +a; SERVER_PORT=0 mvn -o -q test -Dtest=LiveCassandraStoryPlaybackIT -Dlive.cassandra=true</pre>
 */
@EnabledIfSystemProperty(named = "live.cassandra", matches = "true")
@SpringBootTest
class LiveCassandraStoryPlaybackIT {

    @Autowired CassandraOperations ops;
    @Autowired StoryByAuthorRepository storyRepo;
    @Autowired StoryLookupRepository lookup;
    @Autowired StoryViewRepository views;
    @Autowired CloseFriendRepository closeFriends;
    @Autowired StorySeenRepository seen;
    @Autowired StoryReactionRepository reactions;
    @Autowired StoryMuteRepository mutes;
    @Autowired StoryHiddenFromRepository hidden;
    @Autowired StoryReplyRepository replies;
    @Autowired StoryActiveAuthorRepository activeAuthors;
    @Autowired StoryActiveIndex index;
    @Autowired StoryEngagementService engagement;

    final InsertOptions ttl = InsertOptions.builder().ttl(3_600).build();

    StoryByAuthorEntity story(UUID author, Instant created) {
        UUID id = UUID.randomUUID();
        StoryByAuthorEntity s = StoryByAuthorEntity.builder().authorId(author).createdAt(created).storyId(id).storyType("IMAGE")
                .visibility("PUBLIC").mediaUrl("https://example.test/live-story.jpg").expiresAt(created.plusSeconds(3_600)).build();
        ops.insert(s, ttl);
        ops.insert(StoryLookupEntity.builder().storyId(id).authorId(author).createdAt(created).visibility("PUBLIC")
                .expiresAt(created.plusSeconds(3_600)).build(), ttl);
        return s;
    }

    @Test
    void theNewTablesAndQueriesWorkAgainstARealCassandra() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), viewer = UUID.randomUUID(), friend = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        StoryByAuthorEntity a1 = story(a, now.minusSeconds(120)), a2 = story(a, now.minusSeconds(60)), b1 = story(b, now.minusSeconds(30));
        try {
            // the tray index: refreshed from the real partitions, bucketed, found by one IN query, removed when empty
            index.refresh(a); index.refresh(b);
            assertThat(index.activeAuthors()).containsKeys(a, b);
            assertThat(index.activeAuthors().get(a)).isEqualTo(a2.getCreatedAt());               // the newest story's time

            // several authors' stories in one round trip (the tray build)
            assertThat(storyRepo.activeStoriesForAuthors(List.of(a, b))).extracting(StoryByAuthorEntity::getStoryId)
                    .containsExactlyInAnyOrder(a1.getStoryId(), a2.getStoryId(), b1.getStoryId());

            // seen: a lightweight transaction, once per viewer and story
            StorySeen row = StorySeen.builder().viewerId(viewer).storyId(a1.getStoryId()).authorId(a).seenAt(now).build();
            InsertOptions once = InsertOptions.builder().withIfNotExists().ttl(3_600).build();
            EntityWriteResult<StorySeen> first = ops.insert(row, once);
            EntityWriteResult<StorySeen> second = ops.insert(row, once);
            assertThat(first.wasApplied()).isTrue();
            assertThat(second.wasApplied()).as("a second insert must not apply").isFalse();
            assertThat(seen.seenIds(viewer)).containsExactly(a1.getStoryId());
            assertThat(seen.find(viewer, a1.getStoryId())).isPresent();
            assertThat(seen.find(viewer, a2.getStoryId())).isEmpty();

            // the viewers list: count and keyset paging, newest first
            ops.insert(StoryViewEntity.builder().storyId(a1.getStoryId()).viewedAt(now.minusSeconds(20)).viewerId(viewer).build(), ttl);
            ops.insert(StoryViewEntity.builder().storyId(a1.getStoryId()).viewedAt(now.minusSeconds(10)).viewerId(friend).build(), ttl);
            assertThat(views.countFor(a1.getStoryId())).isEqualTo(2);
            assertThat(views.recent(a1.getStoryId(), 10)).extracting(StoryViewEntity::getViewerId).containsExactly(friend, viewer);
            assertThat(views.before(a1.getStoryId(), now.minusSeconds(15), 10)).extracting(StoryViewEntity::getViewerId).containsExactly(viewer);

            // reactions: one per viewer, the viewer's own across several stories with one IN query
            ops.insert(StoryReaction.builder().storyId(a1.getStoryId()).userId(viewer).reaction("HEART").reactedAt(now).build(), ttl);
            ops.insert(StoryReaction.builder().storyId(a2.getStoryId()).userId(viewer).reaction("FIRE").reactedAt(now).build(), ttl);
            ops.insert(StoryReaction.builder().storyId(a1.getStoryId()).userId(friend).reaction("WOW").reactedAt(now).build(), ttl);
            assertThat(reactions.forStory(a1.getStoryId())).hasSize(2);
            assertThat(reactions.mine(List.of(a1.getStoryId(), a2.getStoryId()), viewer)).extracting(StoryReaction::getReaction)
                    .containsExactlyInAnyOrder("HEART", "FIRE");

            // mute and hide-from (no TTL), and the batched "who hides from me / who has me as a close friend" lookups
            mutes.save(StoryMute.builder().viewerId(viewer).authorId(b).mutedAt(now).build());
            assertThat(mutes.forViewer(viewer)).extracting(StoryMute::getAuthorId).containsExactly(b);
            hidden.save(StoryHiddenFrom.builder().authorId(a).hiddenUserId(viewer).addedAt(now).build());
            assertThat(hidden.amongAuthors(List.of(a, b), viewer)).extracting(StoryHiddenFrom::getAuthorId).containsExactly(a);
            assertThat(hidden.find(a, viewer)).isPresent();
            closeFriends.save(CloseFriendEntity.builder().ownerId(b).friendId(viewer).addedAt(now).build());
            assertThat(closeFriends.amongOwners(List.of(a, b), viewer)).extracting(CloseFriendEntity::getOwnerId).containsExactly(b);

            // replies
            ops.insert(StoryReply.builder().storyId(a1.getStoryId()).repliedAt(now).userId(viewer).messageId(7L).build(), ttl);
            assertThat(replies.forStory(a1.getStoryId())).hasSize(1);

            // PATCH: the audience and reply policy change, and the row keeps (about) its remaining lifetime
            engagement.patch(a, a1.getStoryId(), new StoryDtos.PatchRequest("CLOSE_FRIENDS", "FRIENDS", false));
            StoryLookupEntity meta = lookup.findById(a1.getStoryId()).orElseThrow();
            assertThat(meta.getVisibility()).isEqualTo("CLOSE_FRIENDS");
            assertThat(meta.getReplyPolicy()).isEqualTo("FRIENDS");
            assertThat(meta.getAllowSave()).isFalse();
            StoryByAuthorEntity updated = storyRepo.activeStories(a).stream().filter(s -> s.getStoryId().equals(a1.getStoryId())).findFirst().orElseThrow();
            assertThat(updated.getVisibility()).isEqualTo("CLOSE_FRIENDS");
            assertThat(updated.getReplyPolicy()).isEqualTo("FRIENDS");
            assertThat(updated.getMediaUrl()).as("other columns are untouched").isEqualTo("https://example.test/live-story.jpg");
            Integer remaining = ops.getCqlOperations().queryForObject("SELECT TTL(visibility) FROM story_lookup WHERE story_id = ?", Integer.class, a1.getStoryId());
            assertThat(remaining).isBetween(3_000, 3_600);

            // the index drops an author once their stories are gone
            storyRepo.delete(b, b1.getCreatedAt(), b1.getStoryId());
            index.refresh(b);
            assertThat(index.activeAuthors()).doesNotContainKey(b);
        } finally {
            for (StoryByAuthorEntity s : List.of(a1, a2, b1)) {
                storyRepo.delete(s.getAuthorId(), s.getCreatedAt(), s.getStoryId());
                lookup.deleteById(s.getStoryId());
                ops.getCqlOperations().execute("DELETE FROM story_views_by_story WHERE story_id = ?", s.getStoryId());
                ops.getCqlOperations().execute("DELETE FROM story_reactions WHERE story_id = ?", s.getStoryId());
                ops.getCqlOperations().execute("DELETE FROM story_replies_by_story WHERE story_id = ?", s.getStoryId());
            }
            ops.getCqlOperations().execute("DELETE FROM story_seen_by_viewer WHERE viewer_id = ?", viewer);
            mutes.remove(viewer, b);
            hidden.remove(a, viewer);
            closeFriends.delete(b, viewer);
            activeAuthors.remove(index.bucketOf(a), a);
            activeAuthors.remove(index.bucketOf(b), b);
            assertThat(storyRepo.activeStories(a)).as("the test cleaned up after itself").isEmpty();
            assertThat(seen.seenIds(viewer)).isEmpty();
        }
    }
}

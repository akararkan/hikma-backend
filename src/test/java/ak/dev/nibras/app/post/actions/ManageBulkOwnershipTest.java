package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.activity.v2.ActivityContentResolver;
import ak.dev.nibras.app.activity.v2.ActivityRedisState;
import ak.dev.nibras.app.activity.v2.ManageBulkService;
import ak.dev.nibras.app.activity.v2.ManageDtos;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityLikesPageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * AC1 / AC8 for posts: the bulk call goes through the REAL single-item service (CassandraPostService over the post-actions fake store),
 * so the owner check, the moderation lock and the idempotency are the ones of the single delete, not a copy. Foreign, unknown, held
 * and removed ids are skipped and counted, and nothing of theirs changes.
 */
class ManageBulkOwnershipTest {

    PostWorld w;
    CassandraStoryService stories = mock(CassandraStoryService.class);
    StoryLookupRepository storyLookups = mock(StoryLookupRepository.class);
    ActivityRedisState redis = mock(ActivityRedisState.class);
    ManageBulkService bulk;

    @BeforeEach
    void wire() {
        w = new PostWorld();
        bulk = new ManageBulkService(w.service, stories, mock(CassandraCommentService.class), mock(CassandraReactionService.class),
                mock(CommentLookupRepository.class), mock(CommentByPostRepository.class), mock(ReplyByCommentRepository.class),
                mock(CommentByAuthorRepository.class), mock(ReactionByPostRepository.class), mock(ReactionByUserRepository.class),
                mock(ActivityLikesPageRepository.class), mock(CommentReactionRepository.class), mock(CommentReactionByUserRepository.class),
                storyLookups, mock(ActivityContentResolver.class), redis);
        when(storyLookups.findById(any(UUID.class))).thenReturn(Optional.empty());
    }

    private static List<String> ids(UUID... ids) { List<String> l = new ArrayList<>(); for (UUID i : ids) l.add(i.toString()); return l; }

    @Test
    void mineAreDeletedAndForeignUnknownHeldAndRemovedAreSkippedUntouched() {
        PostByIdEntity mine1 = w.text("mine one"), mine2 = w.add("REEL", "PUBLISHED", "a reel");
        PostByIdEntity theirs = w.text("theirs");
        theirs.setAuthorId(w.other);
        PostByIdEntity held = w.add("TEXT", "PENDING_REVIEW", "held");
        PostByIdEntity removed = w.add("TEXT", "REMOVED", "removed");
        UUID unknown = UUID.randomUUID();

        ManageDtos.BulkResult r = bulk.deletePosts(w.author, ids(mine1.getId(), theirs.getId(), unknown, held.getId(), mine2.getId(), removed.getId()));

        assertThat(r.done()).isEqualTo(2);
        assertThat(r.skipped()).isEqualTo(4);
        assertThat(r.doneIds()).containsExactly(mine1.getId().toString(), mine2.getId().toString());
        assertThat(r.restorableIds()).containsExactly(mine1.getId().toString(), mine2.getId().toString());
        assertThat(w.row(mine1.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.row(mine2.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.row(theirs.getId()).getStatus()).as("somebody else's post is not touched").isEqualTo("PUBLISHED");
        assertThat(w.row(held.getId()).getStatus()).as("the moderation lock of the single delete holds").isEqualTo("PENDING_REVIEW");
        assertThat(w.row(removed.getId()).getStatus()).isEqualTo("REMOVED");
        verify(redis).evictManageCounts(w.author);
    }

    @Test
    void theCallerIsTheOnlyActorAndRepeatsCountOnce() {
        PostByIdEntity mine = w.text("mine");
        ManageDtos.BulkResult r = bulk.deletePosts(w.author, ids(mine.getId(), mine.getId(), mine.getId()));
        assertThat(r.done()).isEqualTo(1);
        assertThat(r.skipped()).isZero();
        // a second call, from the other user, with the same id, does nothing
        ManageDtos.BulkResult again = bulk.deletePosts(w.other, ids(mine.getId()));
        assertThat(again.done()).isZero();
        assertThat(again.skipped()).isEqualTo(1);
        // the author asks again: already deleted is skipped, not done
        ManageDtos.BulkResult repeat = bulk.deletePosts(w.author, ids(mine.getId()));
        assertThat(repeat.done()).isZero();
        assertThat(repeat.skipped()).isEqualTo(1);
        assertThat(repeat.restorableIds()).isEmpty();
    }

    @Test
    void undoRestoresOwnPostsInPlaceAndRefusesForeignOnes() {
        PostByIdEntity mine = w.text("mine"), theirs = w.text("theirs");
        theirs.setAuthorId(w.other);
        bulk.deletePosts(w.author, ids(mine.getId()));
        bulk.deletePosts(w.other, ids(theirs.getId()));
        assertThat(w.row(theirs.getId()).getStatus()).isEqualTo("DELETED");

        ManageDtos.BulkResult r = bulk.restorePosts(w.author, ids(mine.getId(), theirs.getId()));
        assertThat(r.done()).isEqualTo(1);
        assertThat(r.skipped()).isEqualTo(1);
        assertThat(r.doneIds()).containsExactly(mine.getId().toString());
        assertThat(r.restorableIds()).isNull();
        assertThat(w.row(mine.getId()).getStatus()).isEqualTo("PUBLISHED");
        assertThat(w.row(mine.getId()).getCreatedAt()).isEqualTo(java.time.Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(w.row(theirs.getId()).getStatus()).as("not the caller's: stays deleted").isEqualTo("DELETED");
    }

    @Test
    void aPurgedPostCannotBeRestoredAndIsSkipped() {
        PostByIdEntity mine = w.text("mine");
        bulk.deletePosts(w.author, ids(mine.getId()));
        w.row(mine.getId()).setStatusBeforeDelete(null);                      // a purge claimed it
        ManageDtos.BulkResult r = bulk.restorePosts(w.author, ids(mine.getId()));
        assertThat(r.done()).isZero();
        assertThat(r.skipped()).isEqualTo(1);
        assertThat(w.row(mine.getId()).getStatus()).isEqualTo("DELETED");
    }

    @Test
    void anIdThatIsAStoryGoesToTheStoryServiceWhichChecksItsOwner() {
        UUID myStory = UUID.randomUUID(), theirStory = UUID.randomUUID();
        when(storyLookups.findById(myStory)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(myStory).authorId(w.author).build()));
        when(storyLookups.findById(theirStory)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(theirStory).authorId(w.other).build()));
        doThrow(new SecurityException("not yours")).when(stories).deleteStory(theirStory, w.author);

        ManageDtos.BulkResult r = bulk.deletePosts(w.author, ids(myStory, theirStory));
        assertThat(r.done()).isEqualTo(1);
        assertThat(r.skipped()).isEqualTo(1);
        assertThat(r.doneIds()).containsExactly(myStory.toString());
        assertThat(r.restorableIds()).as("a story cannot be restored").isEmpty();
        verify(stories).deleteStory(myStory, w.author);
        verify(stories).deleteStory(theirStory, w.author);
        // and it is never restorable
        assertThat(bulk.restorePosts(w.author, ids(myStory)).skipped()).isEqualTo(1);
    }

    @Test
    void theShapeOfTheRequestIsCheckedBeforeAnythingIsDone() {
        PostByIdEntity mine = w.text("mine");
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) tooMany.add(UUID.randomUUID().toString());
        assertThatThrownBy(() -> bulk.deletePosts(w.author, tooMany)).isInstanceOfSatisfying(AppException.class,
                e -> { assertThat(e.getErrorCode()).isEqualTo("TOO_MANY_IDS"); assertThat(e.getStatus().value()).isEqualTo(400); });
        assertThatThrownBy(() -> bulk.deletePosts(w.author, List.of(mine.getId().toString(), "not-a-uuid")))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_ID"));
        assertThatThrownBy(() -> bulk.deletePosts(w.author, List.of())).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_ID"));
        assertThatThrownBy(() -> bulk.deletePosts(w.author, null)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_ID"));
        assertThat(w.row(mine.getId()).getStatus()).as("the whole request is refused, nothing was done").isEqualTo("PUBLISHED");
        // exactly 100 is fine
        List<String> hundred = new ArrayList<>();
        for (int i = 0; i < 100; i++) hundred.add(UUID.randomUUID().toString());
        ManageDtos.BulkResult r = bulk.deletePosts(w.author, hundred);
        assertThat(r.done() + r.skipped()).isEqualTo(100);
    }

    @Test
    void aHundredDeletesAreNotStoppedByThePerItemRateLimit() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 100; i++) ids.add(w.text("p" + i).getId().toString());
        ManageDtos.BulkResult r = bulk.deletePosts(w.author, ids);
        assertThat(r.done()).isEqualTo(100);
        assertThat(r.skipped()).isZero();
        assertThat(bulk.restorePosts(w.author, ids).done()).isEqualTo(100);
    }
}

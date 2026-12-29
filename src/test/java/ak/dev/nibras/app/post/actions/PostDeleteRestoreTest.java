package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.post.cassandra.entity.DeletedPostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.DeleteOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Soft delete, restore and Recently deleted: owner matrix, idempotency, what stays and what leaves, events, audit. */
class PostDeleteRestoreTest {

    PostWorld w;
    CassandraPostService svc;
    GuestVisibilityChangedPublisher guest = mock(GuestVisibilityChangedPublisher.class);

    @BeforeEach
    void wire() {
        w = new PostWorld();
        svc = w.service;
        ReflectionTestUtils.setField(svc, "guestPurge", guest);
    }

    // ── delete: owner matrix ──────────────────────────────────────────────

    @Test
    void theOwnerSoftDeletesAndTheRowIsMarkedNotDestroyed() {
        PostByIdEntity p = w.text("my words");
        assertThat(svc.deletePost(p.getId(), w.author)).isEqualTo(DeleteOutcome.DELETED);
        PostByIdEntity r = w.row(p.getId());
        assertThat(r.getStatus()).isEqualTo("DELETED");
        assertThat(r.getStatusBeforeDelete()).isEqualTo("PUBLISHED");
        assertThat(r.getDeletedAt()).isNotNull();
        assertThat(Duration.between(r.getDeletedAt(), r.getPurgeAfter())).isEqualTo(Duration.ofDays(30));
        assertThat(r.getVersion()).isEqualTo(1L);
        assertThat(r.getTextContent()).as("the words stay until the purge, so a restore loses nothing").isEqualTo("my words");
    }

    @Test
    void anotherUserCannotDeleteAndNothingChanges() {
        PostByIdEntity p = w.text("mine");
        assertThatThrownBy(() -> svc.deletePost(p.getId(), w.other)).isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("PUBLISHED");
        verifyNoInteractions(w.purger);
    }

    @Test
    void anUnknownPostIs404() {
        assertThatThrownBy(() -> svc.deletePost(UUID.randomUUID(), w.author)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void deletingTwiceIsASuccessBothTimesAndWritesOnce() {
        PostByIdEntity p = w.text("mine");
        assertThat(svc.deletePost(p.getId(), w.author)).isEqualTo(DeleteOutcome.DELETED);
        int writes = w.lwtCalls;
        assertThat(svc.deletePost(p.getId(), w.author)).isEqualTo(DeleteOutcome.ALREADY_DELETED);
        assertThat(w.lwtCalls).isEqualTo(writes);
        verify(w.events, times(1)).deleted(eq(p.getId()), eq(w.author), any());
        verify(w.audit, times(1)).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.DELETE), any());
    }

    @Test
    void aPostModeratorsHoldCannotBeDeletedByItsAuthor() {
        for (String status : List.of("REMOVED", "PENDING_REVIEW", "REJECTED")) {
            PostByIdEntity p = w.add("TEXT", status, "evidence");
            assertThatThrownBy(() -> svc.deletePost(p.getId(), w.author)).as(status).isInstanceOf(ForbiddenException.class);
            assertThat(w.row(p.getId()).getStatus()).isEqualTo(status);
        }
    }

    @Test
    void twoDevicesDeletingAtOnceHaveOneWinnerAndNoError() {
        PostByIdEntity p = w.text("mine");
        w.raceBeforeNextWrite = stored -> svc.deletePost(stored.getId(), w.author);        // the other device's delete lands first
        assertThat(svc.deletePost(p.getId(), w.author)).isEqualTo(DeleteOutcome.ALREADY_DELETED);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        verify(w.events, times(1)).deleted(eq(p.getId()), eq(w.author), any());
    }

    // ── what a delete does and does not do ────────────────────────────────

    @Test
    void aDeleteHidesEverywhereButCascadesNothing() {
        PostByIdEntity p = w.text("hello #nibras");
        svc.deletePost(p.getId(), w.author);
        verify(w.byAuthor).deleteRow(eq(w.author), eq(p.getCreatedAt()), eq(p.getId()));
        verify(w.search).deleteAsync(p.getId());
        verify(w.hashtags).clearEntitiesForPost(eq(p.getId()), eq("hello #nibras"), any());
        verify(w.feedSignals).postRemoved(p.getId());
        verify(guest).postVisibilityChanged(p.getId());
        verify(w.queue).schedule(eq(p.getId()), eq(w.author), eq(w.row(p.getId()).getPurgeAfter()));
        assertThat(w.trash).hasSize(1);
        assertThat(w.trash.get(0).getPostId()).isEqualTo(p.getId());
        // no destructive cascade: the purge routine was never invoked and no file was touched
        verifyNoInteractions(w.purger);
        verifyNoInteractions(w.mediaIngest);
    }

    @Test
    void theTrashRowHoldsNoText() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp", "/api/v1/media/a/2.webp");
        svc.deletePost(p.getId(), w.author);
        DeletedPostByAuthorEntity row = w.trash.get(0);
        assertThat(row.getThumbnailUrl()).isEqualTo("/api/v1/media/a/1.webp");
        assertThat(row.toString()).doesNotContain("an album");
    }

    @Test
    void aDeletedReelLeavesTheReelsListAndGivesBackItsPinSlot() {
        PostByIdEntity p = w.add("REEL", "PUBLISHED", "a reel");
        when(w.reelMeta.one(p.getId())).thenReturn(Optional.of(new ReelMetaStore.Meta(p.getId(), w.author, null, null, null, null,
                false, "EVERYONE", true, false, List.of(), null, Instant.now(), Instant.now())));
        svc.deletePost(p.getId(), w.author);
        verify(w.reelsByDay).deleteRow(any(), eq(p.getCreatedAt()), eq(p.getId()));
        verify(w.reelMeta).setPinned(p.getId(), w.author, false);
        verify(w.reelMeta, never()).delete(any());                 // the viewer rows stay until the purge
    }

    @Test
    void aFailingStepNeverFailsTheDelete() {
        PostByIdEntity p = w.text("mine");
        doThrow(new IllegalStateException("es down")).when(w.search).deleteAsync(any());
        doThrow(new IllegalStateException("cassandra hiccup")).when(w.byAuthor).deleteRow(any(), any(), any());
        assertThat(svc.deletePost(p.getId(), w.author)).isEqualTo(DeleteOutcome.DELETED);
    }

    @Test
    void theSystemHardPathHidesThenPurgesAtOnceAndNeverEntersTheTrash() {
        PostByIdEntity p = w.text("cancelled upload");
        assertThat(svc.purgeNow(p.getId())).isTrue();
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        verify(w.purger).purgeAsync(p.getId(), false);
        assertThat(w.trash).isEmpty();
        verify(w.queue).schedule(eq(p.getId()), eq(w.author), any());           // the daily job finishes it if the background run fails
        assertThat(svc.purgeNow(UUID.randomUUID())).isFalse();
    }

    // ── restore ───────────────────────────────────────────────────────────

    @Test
    void restoreBringsBackStatusDateAndEveryIndex() {
        PostByIdEntity p = w.text("hello #nibras");
        svc.deletePost(p.getId(), w.author);
        PostByIdEntity back = svc.restorePost(p.getId(), w.author);
        assertThat(back.getStatus()).isEqualTo("PUBLISHED");
        assertThat(back.getStatusBeforeDelete()).isNull();
        assertThat(back.getDeletedAt()).isNull();
        assertThat(back.getPurgeAfter()).isNull();
        assertThat(back.getCreatedAt()).as("same date, same place").isEqualTo(p.getCreatedAt());
        assertThat(back.getVersion()).isEqualTo(2L);
        verify(w.byAuthor).save(any());
        verify(w.search).indexAsync(any());
        verify(w.hashtags).reindexEntitiesForPost(eq(p.getId()), eq(w.author), eq("TEXT"), eq("hello #nibras"), eq("hello #nibras"), any(), any());
        verify(w.deletedIndex).deleteRow(eq(w.author), any(), eq(p.getId()));
        verify(w.queue).cancel(p.getId());
        verify(w.events).restored(eq(p.getId()), eq(w.author), eq(2L));
        verify(w.audit).record(p.getId(), w.author, PostActionAudit.RESTORE, List.of());
        verify(guest, times(2)).postVisibilityChanged(p.getId());          // once for the delete, once for the restore
    }

    @Test
    void restoreIsIdempotentAndAFollowerNeverHearsOfIt() {
        PostByIdEntity p = w.text("mine");
        svc.deletePost(p.getId(), w.author);
        svc.restorePost(p.getId(), w.author);
        int writes = w.lwtCalls;
        assertThat(svc.restorePost(p.getId(), w.author).getStatus()).isEqualTo("PUBLISHED");
        assertThat(w.lwtCalls).isEqualTo(writes);
        verify(w.events, times(1)).restored(any(), any(), any());
    }

    @Test
    void restoreIsTheOwnersAlone() {
        PostByIdEntity p = w.text("mine");
        svc.deletePost(p.getId(), w.author);
        assertThatThrownBy(() -> svc.restorePost(p.getId(), w.other)).isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        assertThatThrownBy(() -> svc.restorePost(UUID.randomUUID(), w.author)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void aPurgedPostCannotBeRestored() {
        PostByIdEntity p = w.text("mine");
        svc.deletePost(p.getId(), w.author);
        PostLwt.applyTo(w.row(p.getId()), PostLwt.scrubSet(Instant.now()));         // what the purge leaves behind
        assertThatThrownBy(() -> svc.restorePost(p.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
    }

    @Test
    void aPostDeletedBeforeThisFeatureHasNothingToRestore() {
        PostByIdEntity legacy = w.add("TEXT", "DELETED", null);
        assertThatThrownBy(() -> svc.restorePost(legacy.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void aRemovedPostIsNotRestoredByItsAuthor() {
        PostByIdEntity p = w.add("TEXT", "REMOVED", "taken down");
        assertThatThrownBy(() -> svc.restorePost(p.getId(), w.author)).isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("REMOVED");
    }

    @Test
    void anArchivedPostComesBackArchived() {
        PostByIdEntity p = w.add("TEXT", "ARCHIVED", "archived");
        svc.deletePost(p.getId(), w.author);
        assertThat(svc.restorePost(p.getId(), w.author).getStatus()).isEqualTo("ARCHIVED");
    }

    // ── Recently deleted list ─────────────────────────────────────────────

    @Test
    void theListShowsOnlyMyRestorablePostsNewestFirstWithoutText() {
        PostByIdEntity a = w.album("/api/v1/media/a/1.webp");
        PostByIdEntity b = w.text("second");
        svc.deletePost(a.getId(), w.author);
        svc.deletePost(b.getId(), w.author);
        when(w.deletedIndex.firstPage(eq(w.author), anyInt())).thenReturn(List.of(w.trash.get(1), w.trash.get(0)));
        var page = svc.recentlyDeleted(w.author, null, 20);
        assertThat(page.items()).extracting(PostByIdEntity::getId).containsExactly(b.getId(), a.getId());
        assertThat(page.next()).isNull();
    }

    @Test
    void thePageSkipsPurgedHeldAndForeignRowsAndGivesACursorWhenFull() {
        PostByIdEntity mine = w.text("mine");
        PostByIdEntity purged = w.text("purged");
        PostByIdEntity held = w.text("held");
        svc.deletePost(mine.getId(), w.author);
        svc.deletePost(purged.getId(), w.author);
        svc.deletePost(held.getId(), w.author);
        PostLwt.applyTo(w.row(purged.getId()), PostLwt.scrubSet(Instant.now()));
        w.row(held.getId()).setModeratorHold(true);
        when(w.deletedIndex.firstPage(eq(w.author), eq(3))).thenReturn(List.copyOf(w.trash));
        var page = svc.recentlyDeleted(w.author, null, 3);
        assertThat(page.items()).extracting(PostByIdEntity::getId).containsExactly(mine.getId());
        assertThat(page.next()).as("a full page hands out the cursor").isNotNull();
    }

    // ── delete forever ────────────────────────────────────────────────────

    @Test
    void deleteForeverNeedsADeletedPostOfMineAndGoesThroughThePurgeRoutine() {
        PostByIdEntity p = w.text("mine");
        assertThatThrownBy(() -> svc.deleteForever(p.getId(), w.author)).as("a live post is not in the list").isInstanceOf(ResourceNotFoundException.class);
        svc.deletePost(p.getId(), w.author);
        assertThatThrownBy(() -> svc.deleteForever(p.getId(), w.other)).isInstanceOf(ForbiddenException.class);
        svc.deleteForever(p.getId(), w.author);
        verify(w.purger).deleteForever(any(PostByIdEntity.class), any(Instant.class));
    }

    @Test
    void deleteForeverOfAPurgedPostIsAHarmlessRepeat() {
        PostByIdEntity p = w.text("mine");
        svc.deletePost(p.getId(), w.author);
        PostLwt.applyTo(w.row(p.getId()), PostLwt.scrubSet(Instant.now()));
        svc.deleteForever(p.getId(), w.author);
        verify(w.purger, never()).deleteForever(any(), any());
    }

    private static int anyInt() { return org.mockito.ArgumentMatchers.anyInt(); }
    @SuppressWarnings("unused") private static boolean unused() { return anyBoolean(); }
}

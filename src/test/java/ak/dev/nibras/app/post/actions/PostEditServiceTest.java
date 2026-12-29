package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.EditPostCommand;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.EditResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The row-level edit: owner rules, version, race safety, moderation hands-off, what a no-op or an old client does. */
class PostEditServiceTest {

    PostWorld w;
    CassandraPostService svc;
    GuestVisibilityChangedPublisher guest = mock(GuestVisibilityChangedPublisher.class);

    @BeforeEach
    void wire() {
        w = new PostWorld();
        svc = w.service;
        ReflectionTestUtils.setField(svc, "guestPurge", guest);
    }

    private EditPostCommand visibility(String v) {
        return new EditPostCommand(null, v, null, null, null, null, null, null, null, null, null);
    }

    private static ModerationOutcome held() {
        return new ModerationOutcome(ModerationStatus.IN_REVIEW, null, null, 0, null, "MODEL", null);
    }

    private static ModerationOutcome limited() {
        return new ModerationOutcome(ModerationStatus.APPROVED, null, null, 0, null, "MODEL", null)
                .withText(new ModerationOutcome.TextExtras(null, "mod.limited", true, true, false, null, false, "post"));
    }

    // ── owner matrix ──────────────────────────────────────────────────────

    @Test
    void theOwnerEditsAndTheVersionAndEditedAtMove() {
        PostByIdEntity p = w.text("old words");
        EditResult r = svc.applyEdit(p.getId(), w.author, w.text("new words", null));
        assertThat(r.changed()).isTrue();
        assertThat(r.fields()).containsExactly("text");
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("new words");
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
        assertThat(w.row(p.getId()).getEditedAt()).isNotNull();
        assertThat(w.row(p.getId()).getCreatedAt()).isEqualTo(p.getCreatedAt());      // the date never moves
    }

    @Test
    void anotherUserCannotEditAndNothingChanges() {
        PostByIdEntity p = w.text("old");
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.other, w.text("hacked", null))).isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
        assertThat(w.lwtCalls).isZero();
    }

    @Test
    void aDeletedOrUnknownPostIsNotEditable() {
        PostByIdEntity gone = w.add("TEXT", "DELETED", "x");
        assertThat(svc.applyEdit(gone.getId(), w.author, w.text("y", null))).isNull();
        assertThat(svc.applyEdit(UUID.randomUUID(), w.author, w.text("y", null))).isNull();
    }

    // ── the author cannot touch what moderators hold ──────────────────────

    @Test
    void removedHeldAndRejectedPostsAreLockedForTheirAuthor() {
        for (String status : List.of("REMOVED", "PENDING_REVIEW", "REJECTED")) {
            PostByIdEntity p = w.add("TEXT", status, "words");
            assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("new", null)))
                    .as(status).isInstanceOf(ForbiddenException.class);
            assertThat(w.row(p.getId()).getTextContent()).isEqualTo("words");
            assertThat(w.row(p.getId()).getStatus()).isEqualTo(status);
        }
    }

    // ── version / If-Match ────────────────────────────────────────────────

    @Test
    void aStaleIfMatchIsA409AndNothingIsWritten() {
        PostByIdEntity p = w.text("old");
        p.setVersion(4L);
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("new", 3L)))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("VERSION_CONFLICT");
                    assertThat(e.getStatus().value()).isEqualTo(409);
                });
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
    }

    @Test
    void theRightIfMatchWinsAndWithoutOneTheLastWriteWinsButTheVersionStillMoves() {
        PostByIdEntity p = w.text("old");
        svc.applyEdit(p.getId(), w.author, w.text("one", 0L));
        svc.applyEdit(p.getId(), w.author, w.text("two", null));        // no header
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("two");
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(2L);
    }

    @Test
    void aNullVersionIsTreatedAsZero() {
        PostByIdEntity p = w.text("legacy row");
        assertThat(p.getVersion()).isNull();
        svc.applyEdit(p.getId(), w.author, w.text("edited", 0L));
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
    }

    // ── race: delete vs edit ──────────────────────────────────────────────

    @Test
    void anEditThatLosesToADeleteNeverResurrectsThePost() {
        PostByIdEntity p = w.text("old");
        w.raceBeforeNextWrite = stored -> svc.deletePost(stored.getId(), w.author);     // the delete wins just before the edit's write
        EditResult r = svc.applyEdit(p.getId(), w.author, w.text("new", null));
        assertThat(r).as("answered like a missing post").isNull();
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
    }

    @Test
    void anEditThatLosesToAnotherEditRetriesOnTheNewVersion() {
        PostByIdEntity p = w.text("old");
        w.raceBeforeNextWrite = stored -> { stored.setVersion(5L); stored.setVisibility("FOLLOWERS_ONLY"); };
        EditResult r = svc.applyEdit(p.getId(), w.author, w.text("new", null));
        assertThat(r.changed()).isTrue();
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("new");
        assertThat(w.row(p.getId()).getVisibility()).as("the other edit survives").isEqualTo("FOLLOWERS_ONLY");
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(6L);
    }

    @Test
    void anEditThatLosesToAModerationTakedownIsRefused() {
        PostByIdEntity p = w.text("old");
        w.raceBeforeNextWrite = stored -> { stored.setStatus("REMOVED"); stored.setVersion(1L); };
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("new", null))).isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("REMOVED");
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
    }

    // ── moderation re-check ───────────────────────────────────────────────

    @Test
    void aBlockedEditKeepsTheOldText() {
        PostByIdEntity p = w.text("old");
        when(w.moderation.submitOrThrow(any())).thenThrow(new BadRequestException("blocked", "CONTENT_BLOCKED"));
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("bad", null))).isInstanceOf(BadRequestException.class);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
        assertThat(w.lwtCalls).isZero();
    }

    @Test
    void aHeldEditHidesThePostAndWithdrawsItFromSearchAndTags() {
        PostByIdEntity p = w.text("hello #nibras");
        when(w.moderation.submitOrThrow(any())).thenReturn(held());
        svc.applyEdit(p.getId(), w.author, w.text("borderline", null));
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("PENDING_REVIEW");
        verify(w.search).deleteAsync(p.getId());
        verify(w.hashtags).clearEntitiesForPost(eq(p.getId()), eq("hello #nibras"), any());
        verify(w.search, never()).indexAsync(any());
        verify(guest).postVisibilityChanged(p.getId());
    }

    @Test
    void aLimitedCaptionWritesNoTagOrMentionRows() {
        PostByIdEntity p = w.text("fine");
        when(w.moderation.submitOrThrow(any())).thenReturn(limited());
        svc.applyEdit(p.getId(), w.author, w.text("a limited caption #tag @someone", null));
        assertThat(w.row(p.getId()).getLimited()).isTrue();
        verify(w.hashtags, never()).reindexEntitiesForPost(any(), any(), any(), any(), any(), any(), any());
        verify(w.hashtags, never()).indexEntitiesForPost(any(), any(), any(), any(), any(), any());
        verify(w.hashtags).clearEntitiesForPost(eq(p.getId()), eq("fine"), any());       // newly limited: out of the tag pages
    }

    @Test
    void anOrdinaryTextEditReindexesTagsWithOldAndNewText() {
        PostByIdEntity p = w.text("old #a");
        svc.applyEdit(p.getId(), w.author, w.text("new #b", null));
        verify(w.hashtags).reindexEntitiesForPost(eq(p.getId()), eq(w.author), eq("TEXT"), eq("old #a"), eq("new #b"), any(), any());
        verify(w.search).indexAsync(any());
    }

    // ── no-op, validation, other fields ───────────────────────────────────

    @Test
    void anEditThatChangesNothingWritesNothingAndKeepsTheVersion() {
        PostByIdEntity p = w.text("same");
        EditResult r = svc.applyEdit(p.getId(), w.author, w.text("same", null));
        assertThat(r.changed()).isFalse();
        assertThat(w.lwtCalls).isZero();
        assertThat(w.row(p.getId()).getVersion()).isNull();
        verify(guest, never()).postVisibilityChanged(any());
    }

    @Test
    void aTextPostCannotBeEmptiedAndNoTextIsTooLong() {
        PostByIdEntity p = w.text("words");
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("   ", null)))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("TEXT_EMPTY"));
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, w.text("x".repeat(10_001), null)))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("TEXT_TOO_LONG"));
    }

    @Test
    void visibilityIsValidatedAndPurgesTheGuestProjection() {
        PostByIdEntity p = w.text("words");
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, visibility("EVERYONE"))).isInstanceOf(BadRequestException.class);
        EditResult r = svc.applyEdit(p.getId(), w.author, visibility("only_me"));
        assertThat(r.fields()).containsExactly("visibility");
        assertThat(w.row(p.getId()).getVisibility()).isEqualTo("ONLY_ME");
        assertThat(w.row(p.getId()).getEditedAt()).as("a privacy change is not an 'edited' caption").isNull();
        verify(guest).postVisibilityChanged(p.getId());
    }

    @Test
    void aFailingGuestPublisherNeverBlocksTheEdit() {
        PostByIdEntity p = w.text("words");
        doThrow(new RuntimeException("broker down")).when(guest).postVisibilityChanged(any());
        assertThat(svc.applyEdit(p.getId(), w.author, visibility("ONLY_ME")).changed()).isTrue();
    }

    // ── media: remove one, never the last, files never replaced ───────────

    @Test
    void oneImageCanBeRemovedAndItsFileIsQueuedForDeletion() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp", "/api/v1/media/a/2.webp", "/api/v1/media/a/3.webp");
        String second = p.getMediaIds().get(1);
        var cmd = new EditPostCommand(null, null, null, null, null, null, null, null, second, null, null);
        EditResult r = svc.applyEdit(p.getId(), w.author, cmd);
        assertThat(r.removedMediaIndex()).isEqualTo(1);
        assertThat(r.mediaCountBefore()).isEqualTo(3);
        assertThat(w.row(p.getId()).getMediaUrls()).containsExactly("/api/v1/media/a/1.webp", "/api/v1/media/a/3.webp");
        assertThat(w.row(p.getId()).getMediaIds()).hasSize(2).doesNotContain(second);
        assertThat(w.row(p.getId()).getEditedAt()).isNotNull();
        verify(w.mediaIngest).deleteAsset(UUID.fromString(second));
    }

    @Test
    void theLastImageCannotBeRemovedAndAnUnknownOneIs400() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp");
        var last = new EditPostCommand(null, null, null, null, null, null, null, null, p.getMediaIds().get(0), null, null);
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, last))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CANNOT_REMOVE_LAST_MEDIA"));
        var missing = new EditPostCommand(null, null, null, null, null, null, null, null, UUID.randomUUID().toString(), null, null);
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, missing))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MEDIA_NOT_FOUND"));
        assertThat(w.row(p.getId()).getMediaUrls()).hasSize(1);
        verify(w.mediaIngest, never()).deleteAsset(any());
    }

    // ── cover: only a picture the author owns ─────────────────────────────

    @Test
    void aCoverMustBeAPictureTheAuthorOwns() {
        PostByIdEntity p = w.add("REEL", "PUBLISHED", "a reel");
        p.setMediaUrls(List.of("/api/v1/media/v/1.mp4"));
        p.setMediaTypes(List.of("VIDEO"));
        var foreign = new EditPostCommand(null, null, null, null, null, null, null, null, null, "https://evil.example/x.jpg", null);
        assertThatThrownBy(() -> svc.applyEdit(p.getId(), w.author, foreign))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("COVER_INVALID"));
        String mine = "/api/v1/media/c/mine.webp";
        when(w.ownedAssets.canonicalCover(eq(mine), eq(w.author), any())).thenReturn(java.util.Optional.of(mine));
        var ok = new EditPostCommand(null, null, null, null, null, null, null, null, null, mine, null);
        assertThat(svc.applyEdit(p.getId(), w.author, ok).fields()).containsExactly("cover");
        assertThat(w.row(p.getId()).getThumbnailUrl()).isEqualTo(mine);
        assertThat(w.row(p.getId()).getMediaUrls()).as("the video file never changes").containsExactly("/api/v1/media/v/1.mp4");
    }

    // ── audit + events carry names only ───────────────────────────────────

    @Test
    void theAuditRowAndTheEventCarryNamesAndTheVersionOnly() {
        PostByIdEntity p = w.text("secret words");
        EditResult r = svc.applyEdit(p.getId(), w.author, w.text("other secret words", null));
        svc.announceEdit(r.post(), w.author, r.fields());
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("text")));
        verify(w.events).updated(eq(p.getId()), eq(w.author), eq(1L));
    }
}

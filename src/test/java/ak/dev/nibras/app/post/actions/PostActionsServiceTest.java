package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.create.layout.PostLayoutService;
import ak.dev.nibras.app.create.postsettings.PostSettingsService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.DeleteOutcome;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The use cases behind the routes: strict body, one audit row, If-Match across the whole request, rate limits, the trash list. */
class PostActionsServiceTest {

    static final ObjectMapper JSON = new ObjectMapper();
    PostWorld w;
    PostActionsService svc;
    PostHydrator hydrator = mock(PostHydrator.class);
    PostLayoutService layouts = mock(PostLayoutService.class);
    PostSettingsService settings = mock(PostSettingsService.class);
    AtomicLong counter = new AtomicLong();
    StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        w = new PostWorld();
        when(settings.get(any())).thenReturn(PostSettingsService.Settings.DEFAULT);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(any(String.class))).thenAnswer(i -> counter.incrementAndGet());
        when(hydrator.hydrate(any(PostByIdEntity.class))).thenAnswer(i -> {
            PostByIdEntity p = i.getArgument(0);
            return PostResponse.unavailable(p.getId(), p.getPostType(), null).withActions(p.getEditedAt(), p.getVersion(), true);
        });
        svc = new PostActionsService(w.service, hydrator, new RateLimiter(redis), layouts, settings, JSON);
    }

    private com.fasterxml.jackson.databind.JsonNode body(String json) {
        try { return JSON.readTree(json); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ── edit ──────────────────────────────────────────────────────────────

    @Test
    void anOwnerEditAnswersThePostWithTheNewVersionAndWritesOneAuditRowOfNames() {
        PostByIdEntity p = w.text("old");
        PostResponse out = svc.edit(w.author, p.getId(), body("{\"caption\":\"new\",\"visibility\":\"ONLY_ME\"}"), null);
        assertThat(out.version()).isEqualTo(1L);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("new");
        verify(w.audit, times(1)).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("text", "visibility")));
        verify(w.events, times(1)).updated(eq(p.getId()), eq(w.author), eq(1L));
    }

    @Test
    void aLockedFieldIs400AndNothingAtAllIsWritten() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp");
        assertThatThrownBy(() -> svc.edit(w.author, p.getId(), body("{\"caption\":\"x\",\"mediaUrls\":[\"https://evil.example/y.jpg\"]}"), null))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("FIELD_NOT_EDITABLE"));
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("an album");
        assertThat(w.row(p.getId()).getMediaUrls()).containsExactly("/api/v1/media/a/1.webp");
        verifyNoInteractions(w.audit, w.events);
    }

    @Test
    void theOwnerMatrixForEdit() {
        PostByIdEntity p = w.text("old");
        assertThatThrownBy(() -> svc.edit(w.other, p.getId(), body("{\"caption\":\"x\"}"), null)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.edit(UUID.randomUUID(), p.getId(), body("{\"caption\":\"x\"}"), null)).as("an admin id is just another id").isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.edit(w.author, UUID.randomUUID(), body("{\"caption\":\"x\"}"), null)).isInstanceOf(ResourceNotFoundException.class);
        // a userId in the body never makes somebody the author
        assertThatThrownBy(() -> svc.edit(w.other, p.getId(), body("{\"userId\":\"" + w.author + "\",\"authorId\":\"" + w.author + "\",\"caption\":\"x\"}"), null))
                .isInstanceOf(ForbiddenException.class);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
        verifyNoInteractions(w.audit);
    }

    @Test
    void aDeletedOrModeratedPostCannotBeEdited() {
        PostByIdEntity gone = w.add("TEXT", "DELETED", "x");
        assertThatThrownBy(() -> svc.edit(w.author, gone.getId(), body("{\"caption\":\"y\"}"), null)).isInstanceOf(ResourceNotFoundException.class);
        PostByIdEntity removed = w.add("TEXT", "REMOVED", "x");
        assertThatThrownBy(() -> svc.edit(w.author, removed.getId(), body("{\"caption\":\"y\"}"), null)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void ifMatchCoversTheWholeRequestSoALayoutOrCommentToggleIsNotAppliedOnAStaleVersion() {
        PostByIdEntity p = w.text("old");
        p.setVersion(7L);
        assertThatThrownBy(() -> svc.edit(w.author, p.getId(), body("{\"commentsOff\":true}"), "\"6\""))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("VERSION_CONFLICT"));
        verifyNoInteractions(settings, layouts, w.audit);
    }

    @Test
    void aCommentsOnlyEditTogglesTheSettingAndIsAudited() {
        PostByIdEntity p = w.text("old");
        when(settings.get(any())).thenReturn(PostSettingsService.Settings.DEFAULT);
        svc.edit(w.author, p.getId(), body("{\"commentsOff\":true}"), null);
        verify(settings).apply(p.getId(), w.author, false, true, null, null);
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("commentsOff")));
    }

    @Test
    void aLayoutEditGoesThroughTheLayoutService() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp", "/api/v1/media/a/2.webp");
        svc.edit(w.author, p.getId(), body("{\"layout\":{\"mode\":\"GRID\",\"items\":[{\"position\":0,\"altText\":\"a cat\"}]}}"), null);
        verify(layouts).edit(eq(w.author), eq(p.getId()), any(PostLayoutService.LayoutPatch.class));
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("layout")));
    }

    @Test
    void removingAnImageDropsItsLayoutItem() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp", "/api/v1/media/a/2.webp");
        svc.edit(w.author, p.getId(), body("{\"removeMediaId\":\"" + p.getMediaIds().get(0) + "\"}"), null);
        verify(layouts).afterMediaRemoved(p.getId(), 0, 2);
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("media", "layout")));
    }

    @Test
    void anEmptyEditChangesNothingAndLeavesNoAuditRow() {
        PostByIdEntity p = w.text("same");
        svc.edit(w.author, p.getId(), body("{}"), null);
        svc.edit(w.author, p.getId(), body("{\"caption\":\"same\"}"), null);
        verifyNoInteractions(w.audit, w.events);
        assertThat(w.row(p.getId()).getVersion()).isNull();
    }

    // ── rate limits ───────────────────────────────────────────────────────

    @Test
    void theThirtyFirstEditInAMinuteIs429() {
        PostByIdEntity p = w.text("old");
        for (int i = 0; i < 30; i++) svc.edit(w.author, p.getId(), body("{\"caption\":\"v" + i + "\"}"), null);
        assertThatThrownBy(() -> svc.edit(w.author, p.getId(), body("{\"caption\":\"one more\"}"), null))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e -> assertThat(e.getStatus().value()).isEqualTo(429));
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("v29");
    }

    @Test
    void theThirtyFirstDeleteInAMinuteIs429() {
        for (int i = 0; i < 30; i++) svc.delete(w.author, w.text("p" + i).getId());
        PostByIdEntity extra = w.text("extra");
        assertThatThrownBy(() -> svc.delete(w.author, extra.getId())).isInstanceOf(RateLimitExceededException.class);
        assertThat(w.row(extra.getId()).getStatus()).isEqualTo("PUBLISHED");
    }

    // ── delete / restore / forever / list ─────────────────────────────────

    @Test
    void deleteRestoreAndTheOwnerMatrix() {
        PostByIdEntity p = w.text("mine");
        assertThatThrownBy(() -> svc.delete(w.other, p.getId())).isInstanceOf(ForbiddenException.class);
        assertThat(svc.delete(w.author, p.getId())).isEqualTo(DeleteOutcome.DELETED);
        assertThat(svc.delete(w.author, p.getId())).isEqualTo(DeleteOutcome.ALREADY_DELETED);
        assertThatThrownBy(() -> svc.restore(w.other, p.getId())).isInstanceOf(ForbiddenException.class);
        assertThat(svc.restore(w.author, p.getId()).id()).isEqualTo(p.getId());
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("PUBLISHED");
    }

    @Test
    void foreverIsTheOwnersAlone() {
        PostByIdEntity p = w.text("mine");
        svc.delete(w.author, p.getId());
        assertThatThrownBy(() -> svc.deleteForever(w.other, p.getId())).isInstanceOf(ForbiddenException.class);
        svc.deleteForever(w.author, p.getId());
        verify(w.purger).deleteForever(any(PostByIdEntity.class), any());
    }

    @Test
    void theTrashListHasIdTypeThumbnailAndDatesButNoText() {
        PostByIdEntity p = w.album("/api/v1/media/a/1.webp");
        svc.delete(w.author, p.getId());
        when(w.deletedIndex.firstPage(eq(w.author), eq(20))).thenReturn(List.copyOf(w.trash));
        var page = svc.recentlyDeleted(w.author, null, 20);
        assertThat(page.items()).hasSize(1);
        var item = page.items().get(0);
        assertThat(item.id()).isEqualTo(p.getId());
        assertThat(item.type()).isEqualTo("EMBEDDED");
        assertThat(item.thumbnailUrl()).isEqualTo("/api/v1/media/a/1.webp");
        assertThat(item.deletedAt()).isNotNull();
        assertThat(item.purgeAfter()).isAfter(item.deletedAt());
        assertThat(new ObjectMapper().findAndRegisterModules().valueToTree(page).toString()).doesNotContain("an album").doesNotContain("text");
    }

    @Test
    void aBadCursorIs400AndTheLimitIsClamped() {
        assertThatThrownBy(() -> svc.recentlyDeleted(w.author, "not-a-date", 20)).isInstanceOf(BadRequestException.class);
        when(w.deletedIndex.firstPage(eq(w.author), eq(50))).thenReturn(List.of());
        assertThat(svc.recentlyDeleted(w.author, null, 5000).items()).isEmpty();
        verify(w.deletedIndex).firstPage(w.author, 50);
    }

    @SuppressWarnings("unused") private static boolean u() { return anyBoolean(); }
}

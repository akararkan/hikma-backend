package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.security.ContentAccessPolicy;
import ak.dev.nibras.app.post.dto.CommentResponse;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.post.realtime.PostRealtimeEvent;
import ak.dev.nibras.app.post.realtime.PostRealtimeEventType;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.post.cassandra.realtime.FeedRealtimePublisher;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Contract checks that need no database: the policy matrix, old-client JSON, the unavailable card, the realtime payloads. */
class PostActionsContractTest {

    /** The mapper the app uses: ISO dates, NON_NULL inclusion (application.yaml). */
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);

    final UUID owner = UUID.randomUUID(), stranger = UUID.randomUUID();

    // ── policy matrix ─────────────────────────────────────────────────────

    @Test
    void ownerMatrixForEditDeleteRestorePurge() {
        User admin = User.builder().id(UUID.randomUUID()).role(Role.ADMIN).build();
        assertThat(ContentAccessPolicy.canEdit(owner, owner)).isTrue();
        assertThat(ContentAccessPolicy.canDelete(owner, owner)).isTrue();
        assertThat(ContentAccessPolicy.canRestore(owner, owner)).isTrue();
        assertThat(ContentAccessPolicy.canPurge(owner, owner)).isTrue();
        for (UUID other : new UUID[]{stranger, admin.getId(), null}) {
            assertThat(ContentAccessPolicy.canEdit(other, owner)).isFalse();
            assertThat(ContentAccessPolicy.canDelete(other, owner)).isFalse();
            assertThat(ContentAccessPolicy.canRestore(other, owner)).isFalse();
            assertThat(ContentAccessPolicy.canPurge(other, owner)).isFalse();
        }
        assertThat(ContentAccessPolicy.canRestore(owner, null)).as("an ownerless row belongs to nobody").isFalse();
        assertThatThrownBy(() -> ContentAccessPolicy.requireRestore(stranger, owner)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> ContentAccessPolicy.requirePurge(stranger, owner)).isInstanceOf(ForbiddenException.class);
        assertThat(ContentAccessPolicy.canModerate(admin)).as("an admin moderates, which is a different action").isTrue();
    }

    @Test
    void moderatorsHandsLockTheAuthorOut() {
        for (String s : List.of("REMOVED", "PENDING_REVIEW", "REJECTED", "removed")) {
            assertThat(ContentAccessPolicy.isLockedByModeration(s)).as(s).isTrue();
            assertThatThrownBy(() -> ContentAccessPolicy.requireNotLockedByModeration(s)).isInstanceOf(ForbiddenException.class);
        }
        for (String s : new String[]{null, "PUBLISHED", "ARCHIVED", "DELETED"}) {
            assertThat(ContentAccessPolicy.isLockedByModeration(s)).as(String.valueOf(s)).isFalse();
        }
    }

    // ── old clients: not one new key while the new fields are null ────────

    private static PostResponse oldPost() {
        return new PostResponse(UUID.randomUUID(), UUID.randomUUID(), null, "TEXT", "PUBLISHED", "PUBLIC", "hi", null, null, null, null, null,
                null, null, List.of(), List.of(), null, List.of(), 1, 2, 3, 4, 5, false, false, Instant.parse("2026-12-01T10:00:00Z"),
                Instant.parse("2026-12-01T10:00:00Z"), null, null, null, null, null, null, null, null);
    }

    @Test
    void anOldShapePostSerializesWithoutAnyNewKey() {
        JsonNode n = JSON.valueToTree(oldPost());
        for (String k : List.of("editedAt", "version", "canEdit", "unavailable")) assertThat(n.has(k)).as(k).isFalse();
        assertThat(n.has("textContent")).isTrue();
    }

    @Test
    void theNewKeysAppearOnlyWhenFilledAndCanEditOnlyForTheOwner() {
        Instant at = Instant.parse("2026-12-02T08:00:00Z");
        JsonNode mine = JSON.valueToTree(oldPost().withActions(at, 3L, true));
        assertThat(mine.get("editedAt").asText()).isEqualTo("2026-12-02T08:00:00Z");
        assertThat(mine.get("version").asLong()).isEqualTo(3L);
        assertThat(mine.get("canEdit").asBoolean()).isTrue();
        JsonNode theirs = JSON.valueToTree(oldPost().withActions(null, 0L, false));
        assertThat(theirs.has("canEdit")).as("a non-owner never sees the flag").isFalse();
        assertThat(theirs.has("editedAt")).isFalse();
    }

    @Test
    void aLimitedCopyKeepsTheEditFields() {
        PostResponse p = oldPost().withActions(Instant.parse("2026-12-02T08:00:00Z"), 2L, true).withLimited(true, true);
        assertThat(p.version()).isEqualTo(2L);
        assertThat(p.editedAt()).isNotNull();
        assertThat(p.canEdit()).isTrue();
    }

    @Test
    void anOldFeedItemAndCommentSerializeWithoutNewKeys() {
        FeedItemResponse item = new FeedItemResponse(UUID.randomUUID(), UUID.randomUUID(), null, "POST", "TEXT", "preview", null, null,
                1, 2, 3, 4, 5, false, false, Instant.parse("2026-12-01T10:00:00Z"));
        JsonNode n = JSON.valueToTree(item);
        for (String k : List.of("editedAt", "version", "canEdit")) assertThat(n.has(k)).as(k).isFalse();
        assertThat(JSON.valueToTree(item.withActions(Instant.parse("2026-12-02T08:00:00Z"), 4L, true)).get("version").asLong()).isEqualTo(4L);

        CommentResponse c = new CommentResponse(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, "text", null, null, 0, 0, false,
                null, null, Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(JSON.valueToTree(c).has("editedAt")).isFalse();
        assertThat(JSON.valueToTree(c.withEditedAt(Instant.parse("2026-12-02T08:00:00Z"))).has("editedAt")).isTrue();
    }

    @Test
    void anOldReelExtensionSerializesWithoutVersionOrCanEdit() {
        var ext = new ReelViewerDtos.ReelItemExt(UUID.randomUUID(), null, null, null, "c", List.of(), List.of(), null, null, null, null, null,
                null, null, null, null);
        JsonNode n = JSON.valueToTree(ext);
        assertThat(n.has("version")).isFalse();
        assertThat(n.has("canEdit")).isFalse();
    }

    // ── the unavailable card ──────────────────────────────────────────────

    @Test
    void theUnavailableCardCarriesIdTypeAndTheSavedTimeOnly() {
        UUID id = UUID.randomUUID();
        Instant saved = Instant.parse("2026-12-03T09:00:00Z");
        JsonNode n = JSON.valueToTree(PostResponse.unavailable(id, "EMBEDDED", saved));
        assertThat(n.get("unavailable").asBoolean()).isTrue();
        assertThat(n.get("id").asText()).isEqualTo(id.toString());
        assertThat(n.get("postType").asText()).isEqualTo("EMBEDDED");
        for (String leaked : List.of("textContent", "authorId", "author", "mediaUrls", "thumbnailUrl", "locationName", "audioTrackUrl", "shareLink", "layout")) {
            assertThat(n.has(leaked)).as(leaked).isFalse();
        }
    }

    // ── realtime: names and versions, never text ──────────────────────────

    @Test
    void lifecycleEventsGoToThePostStreamAndTheOwnersStreamWithoutText() {
        PostRealtimePublisher post = mock(PostRealtimePublisher.class);
        FeedRealtimePublisher user = mock(FeedRealtimePublisher.class);
        PostLifecycleEvents events = new PostLifecycleEvents();
        ReflectionTestUtils.setField(events, "postStream", post);
        ReflectionTestUtils.setField(events, "userStream", user);
        UUID id = UUID.randomUUID();

        events.updated(id, owner, 4L);
        events.deleted(id, owner, 5L);
        events.restored(id, owner, 6L);

        ArgumentCaptor<PostRealtimeEvent> sent = ArgumentCaptor.forClass(PostRealtimeEvent.class);
        verify(post, times(3)).publish(eq(id), sent.capture());
        assertThat(sent.getAllValues()).extracting(PostRealtimeEvent::getEventType)
                .containsExactly(PostRealtimeEventType.POST_UPDATED, PostRealtimeEventType.POST_DELETED, PostRealtimeEventType.POST_RESTORED);
        assertThat(sent.getAllValues()).extracting(PostRealtimeEvent::getVersion).containsExactly(4L, 5L, 6L);
        assertThat(sent.getAllValues()).allSatisfy(e -> {
            assertThat(e.getTextContent()).isNull();
            assertThat(e.getMediaUrl()).isNull();
        });

        @SuppressWarnings("unchecked") ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(user, times(3)).publishToUser(eq(owner), payload.capture());
        assertThat(payload.getAllValues().get(0)).containsEntry("event", "POST_UPDATED").containsEntry("postId", id.toString()).containsEntry("version", 4L)
                .hasSize(3);
        assertThat(payload.getAllValues().get(1)).containsEntry("event", "POST_DELETED");
        assertThat(payload.getAllValues().get(2)).containsEntry("event", "POST_RESTORED");
    }

    @Test
    void aBrokenStreamNeverBreaksTheAction() {
        PostRealtimePublisher post = mock(PostRealtimePublisher.class);
        FeedRealtimePublisher user = mock(FeedRealtimePublisher.class);
        doThrow(new IllegalStateException("redis down")).when(post).publish(any(), any());
        doThrow(new IllegalStateException("redis down")).when(user).publishToUser(any(), any());
        PostLifecycleEvents events = new PostLifecycleEvents();
        ReflectionTestUtils.setField(events, "postStream", post);
        ReflectionTestUtils.setField(events, "userStream", user);
        events.deleted(UUID.randomUUID(), owner, 1L);                        // no exception
        new PostLifecycleEvents().updated(UUID.randomUUID(), owner, 1L);     // no stream at all: also fine
    }

    // ── RBAC: the policy class is the one source of the rules ─────────────

    @Test
    void everyActionIsDecidedByContentAccessPolicyAndNoRoleIsTestedOutsideIt() throws Exception {
        java.nio.file.Path main = java.nio.file.Paths.get("src/main/java/ak/dev/nibras/app/post");
        for (String f : new String[]{"cassandra/service/CassandraPostService.java", "actions/PostActionsService.java"}) {
            assertThat(java.nio.file.Files.readString(main.resolve(f))).as(f).contains("ContentAccessPolicy");
        }
        for (String f : new String[]{"actions/PostActionsService.java", "actions/PostTrashController.java", "actions/PostPurgeService.java",
                "actions/PostEditPolicy.java", "cassandra/service/CassandraPostService.java"}) {
            assertThat(java.nio.file.Files.readString(main.resolve(f))).as(f).doesNotContain("Role.ADMIN").doesNotContain("hasRole");
        }
    }
}

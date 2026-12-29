package ak.dev.nibras.app.media;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.media.controller.MediaCapabilitiesController;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.service.ProfileMediaVariants;
import ak.dev.nibras.app.media.video.VideoProperties;
import ak.dev.nibras.app.moderation.workflow.WorkflowMode;
import ak.dev.nibras.app.moderation.workflow.WorkflowProperties;
import ak.dev.nibras.app.user.dto.response.ProfileResponse;
import ak.dev.nibras.app.user.entity.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.*;

/** The media capability answer clients switch on, and the optimized avatar / cover block on profiles. */
class MediaCapabilitiesTest {

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private static User user(UUID id) { User u = new User(); u.setId(id); return u; }

    @Test @SuppressWarnings("unchecked")
    void capabilitiesFollowConfigurationAndRollout() {
        ImageOptimizationProperties images = new ImageOptimizationProperties();
        VideoProperties videos = new VideoProperties();
        WorkflowProperties wf = new WorkflowProperties();
        MediaCapabilitiesController c = new MediaCapabilitiesController(images, videos, provider(new ChatMediaProperties()), provider(wf));

        Map<String, Object> off = c.capabilities(null);
        Map<String, Object> img = (Map<String, Object>) off.get("images");
        assertThat(img).containsEntry("mode", "OFF").containsEntry("uploadApi", "LEGACY").containsEntry("heicAccepted", false);
        Map<String, Object> vid = (Map<String, Object>) off.get("videos");
        assertThat((Map<String, Object>) vid.get("maxUploadBytes")).containsEntry("post", 31_457_280L).containsKey("reel").containsKey("chat");
        assertThat((Map<String, Object>) off.get("moderation")).containsEntry("workflowMode", "OFF").containsEntry("newUploadsHeldUntilApproved", false);
        assertThat((Map<String, Object>) ((Map<String, Object>) off.get("chat")).get("flags")).containsKeys("voice", "liveLocation");

        images.setMode("ACTIVE");
        images.setRolloutPercent(100);
        wf.setMode(WorkflowMode.ENFORCE);
        Map<String, Object> on = c.capabilities(user(UUID.randomUUID()));
        assertThat((Map<String, Object>) on.get("images")).containsEntry("uploadApi", "OPTIMIZED").containsEntry("optimizedForMe", true);
        assertThat((Map<String, Object>) on.get("moderation")).containsEntry("newUploadsHeldUntilApproved", true);
        // anonymous: the global answer — optimized only when the rollout is 100 %
        assertThat((Map<String, Object>) c.capabilities(null).get("images")).containsEntry("uploadApi", "OPTIMIZED");
        images.setRolloutPercent(50);
        assertThat((Map<String, Object>) c.capabilities(null).get("images")).containsEntry("uploadApi", "LEGACY");

        images.setRolloutPercent(0);
        assertThat((Map<String, Object>) c.capabilities(user(UUID.randomUUID())).get("images")).containsEntry("uploadApi", "LEGACY");
    }

    @Test void chatAndWorkflowAreOptional() {
        MediaCapabilitiesController c = new MediaCapabilitiesController(new ImageOptimizationProperties(), new VideoProperties(), provider(null), provider(null));
        assertThat(c.capabilities(null)).containsKeys("version", "images", "videos").doesNotContainKeys("chat", "moderation");
    }

    @Test void profileMediaOnlyWhenActiveCachedAndHeldAssetsCarryNothing() {
        ImageOptimizationProperties images = new ImageOptimizationProperties();
        MediaVariantHydrator hydrator = mock(MediaVariantHydrator.class);
        ProfileMediaVariants pm = new ProfileMediaVariants(images, hydrator);
        UUID avatar = UUID.randomUUID(), cover = UUID.randomUUID();

        assertThat(pm.of(avatar, cover)).isEmpty();
        verifyNoInteractions(hydrator);   // OFF / SHADOW: zero cost

        images.setMode("ACTIVE");
        Map<UUID, MediaVariantHydrator.VariantSet> sets = new HashMap<>();
        sets.put(avatar, new MediaVariantHydrator.VariantSet(Map.of("optThumbWebp", "/t.webp", "thumb", "/t.jpg"), false, 150, 150, null, null, false, "THUMBHASH", "#002147"));
        sets.put(cover, MediaVariantHydrator.VariantSet.quarantined(1200, 400, null));
        when(hydrator.load(anySet())).thenReturn(sets);

        Map<UUID, ProfileMediaVariants.ProfileMedia> m = pm.of(avatar, cover, null);
        assertThat(m.get(avatar).variants()).containsEntry("optThumbWebp", "/t.webp");
        assertThat(m.get(avatar).thumbhash()).isEqualTo("THUMBHASH");
        assertThat(m.get(cover).variants()).isEmpty();
        assertThat(m.get(cover).thumbhash()).isNull();

        pm.of(avatar, cover);
        verify(hydrator, times(1)).load(anySet());   // cached
    }

    @Test void profileResponseKeepsItsOldShapeAndAddsTheBlocks() throws Exception {
        ProfileResponse old = new ProfileResponse("n", "a", "t", "c", null, null, null, null, null, null, null, null, List.of(), 0, 0, 0, 0,
                false, false, null, 0, List.of(), List.of(), List.of());
        assertThat(old.avatarMedia()).isNull();
        String json = new ObjectMapper().writeValueAsString(new ProfileResponse("n", "a", "t", "c", null, null, null, null, null, null, null, null,
                List.of(), 0, 0, 0, 0, false, false, null, 0, List.of(), List.of(), List.of(),
                new ProfileMediaVariants.ProfileMedia(Map.of("optMediumWebp", "/m.webp"), "TH", "#123456", null), null));
        assertThat(json).contains("\"avatarMedia\":{\"variants\":{\"optMediumWebp\":\"/m.webp\"},\"thumbhash\":\"TH\",\"dominantColor\":\"#123456\"}");
    }
}

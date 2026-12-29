package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QuarantineKeysTest {

    final UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test
    void onlyAssetScopedPublicKeysAreSealable() {
        assertTrue(QuarantineKeys.sealable("media/" + id + "/720p.mp4"));
        assertTrue(QuarantineKeys.sealable("images/" + id + "/v1/medium.avif"));
        assertTrue(QuarantineKeys.sealable("videos/" + id + "/v1/hls/master.m3u8"));
        assertFalse(QuarantineKeys.sealable("originals/2026/12/" + id + "/source.bin"), "originals are private by prefix already");
        assertFalse(QuarantineKeys.sealable("raw/" + id));
        assertFalse(QuarantineKeys.sealable("posts/media/photo.jpg"), "not asset-scoped");
        assertFalse(QuarantineKeys.sealable("quarantine/media/" + id + "/x.jpg"), "already sealed");
        assertFalse(QuarantineKeys.sealable(null));
    }

    @Test
    void sealAndRestoreAreInverse() {
        String pub = "media/" + id + "/feed.webp";
        String sealed = QuarantineKeys.toSealed(pub);
        assertEquals("quarantine/" + pub, sealed);
        assertTrue(QuarantineKeys.sealed(sealed));
        assertEquals(pub, QuarantineKeys.toPublic(sealed));
        assertEquals(Optional.of(id), QuarantineKeys.assetOf(sealed));
        assertEquals(Optional.of(id), QuarantineKeys.assetOf(pub));
    }

    @Test
    void listingPrefixesCoverEveryPublicRoot() {
        assertEquals(List.of("media/" + id + "/", "images/" + id + "/", "videos/" + id + "/"), QuarantineKeys.publicPrefixesOf(id));
    }

    @Test
    void anAssetIsFoundInsideAnyStoredUrlShape() {
        assertEquals(Optional.of(id), MediaHoldService.assetOfUrl("/api/v1/media/media/" + id + "/feed.webp"));
        assertEquals(Optional.of(id), MediaHoldService.assetOfUrl("https://cdn.example.com/media/" + id + "/feed.webp"));
        assertEquals(Optional.of(id), MediaHoldService.assetOfUrl("images/" + id + "/v1/thumb.webp"));
        assertEquals(Optional.empty(), MediaHoldService.assetOfUrl("/api/v1/media/posts/media/photo.jpg"));
        assertEquals(Optional.empty(), MediaHoldService.assetOfUrl(null));
    }
}

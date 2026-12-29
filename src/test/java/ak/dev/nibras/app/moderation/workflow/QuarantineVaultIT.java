package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.media.config.MediaProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BUCKET-mode CDN: an unapproved asset's public objects leave the CDN's reach (quarantine/) and come back on approval.
 * Real SQL against the local Postgres (rolled back), an in-memory bucket for the objects.
 */
class QuarantineVaultIT extends WorkflowDbSupport {

    WorkflowProperties props;
    MediaProperties media;
    FakeBucketStorage bucket;
    QuarantineVault vault;
    final UUID asset = UUID.randomUUID(), owner = UUID.randomUUID();

    String k(String root, String file) { return root + "/" + asset + "/" + file; }

    @BeforeEach
    void wire() {
        props = enforcing();
        media = new MediaProperties();
        media.getServing().setCdnMode("BUCKET");
        media.getServing().setCdnBase("https://cdn.example.com");
        bucket = new FakeBucketStorage();
        vault = new QuarantineVault(bucket, props, media, jdbc, meters);
        bucket.put(k("media", "feed.webp"), "a");
        bucket.put(k("media", "thumb.webp"), "b");
        bucket.put(k("images", "v1/medium.avif"), "c");
        bucket.put(k("videos", "v1/hls/master.m3u8"), "d");
        bucket.put("originals/2026/12/" + asset + "/source.bin", "orig");     // private by prefix already — untouched
        store.enrol(asset, owner, "post-media", "IMAGE", true, null, "WF_TEST");
    }

    private void approve() { store.cas(asset, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.APPROVED, null, "APPROVED", "t", "system", true, 30); }

    @Test
    void sealMovesEveryPublicObjectOutOfTheCdnsReachAndNothingElse() {
        assertTrue(vault.enabled());
        assertEquals(4, vault.seal(asset));
        for (String key : new String[]{k("media", "feed.webp"), k("media", "thumb.webp"), k("images", "v1/medium.avif"), k("videos", "v1/hls/master.m3u8")}) {
            assertFalse(bucket.has(key), key + " must no longer be public");
            assertTrue(bucket.has("quarantine/" + key), key + " must be sealed");
        }
        assertTrue(bucket.has("originals/2026/12/" + asset + "/source.bin"));
        assertEquals(1L, count("moderation_vault", asset));
        assertEquals(0, vault.seal(asset), "sealing twice is a no-op");
    }

    @Test
    void releaseRestoresThePublicKeysAndLeavesNothingSealed() {
        vault.seal(asset);
        assertEquals(4, vault.release(asset));
        assertTrue(bucket.has(k("media", "feed.webp")));
        assertTrue(bucket.has(k("videos", "v1/hls/master.m3u8")));
        assertTrue(bucket.objects.keySet().stream().noneMatch(s -> s.startsWith("quarantine/")));
        Boolean sealed = jdbc.queryForObject("SELECT sealed FROM moderation_vault WHERE asset_id = :a", java.util.Map.of("a", asset), Boolean.class);
        assertFalse(sealed);
    }

    @Test
    void aFailedDeleteIsReportedAsALeakNotSilentlyAccepted() {
        bucket.undeletable.add(k("media", "feed.webp"));              // the public copy cannot be removed
        assertEquals(-1, vault.seal(asset));
        String err = jdbc.queryForObject("SELECT last_error FROM moderation_vault WHERE asset_id = :a", java.util.Map.of("a", asset), String.class);
        assertTrue(err.startsWith("LEAK"), err);
        assertEquals(1.0, meters.counter("moderation.vault.leak").count());
    }

    @Test
    void aStorageOutageDuringSealIsRetriedBySweeperNotFatal() {
        bucket.failCopies = true;
        assertEquals(-1, vault.seal(asset));
        assertTrue(bucket.has(k("media", "feed.webp")), "nothing half-moved");
        bucket.failCopies = false;
        assertTrue(vault.reconcile(10) >= 1, "the sweeper pass re-seals an unapproved asset that is not sealed");
        assertFalse(bucket.has(k("media", "feed.webp")));
    }

    @Test
    void reconcileSealsARenditionThatWasWrittenAfterIntake() {
        vault.seal(asset);
        bucket.put(k("images", "v1/large.webp"), "late");              // an async worker wrote it after the seal
        jdbc.update("UPDATE moderation_vault SET updated_at = now() - interval '1 hour' WHERE asset_id = :a", java.util.Map.of("a", asset));
        vault.reconcile(10);
        assertFalse(bucket.has(k("images", "v1/large.webp")));
        assertTrue(bucket.has("quarantine/" + k("images", "v1/large.webp")));
    }

    @Test
    void reconcileFinishesAReleaseThatDidNotComplete() {
        vault.seal(asset);
        approve();                                                       // approved, but release() never ran / failed
        vault.reconcile(10);
        assertTrue(bucket.has(k("media", "feed.webp")));
        assertTrue(bucket.objects.keySet().stream().noneMatch(s -> s.startsWith("quarantine/")));
    }

    @Test
    void purgeRemovesTheSealedCopiesToo() {
        vault.seal(asset);
        vault.purge(asset);
        assertTrue(bucket.objects.keySet().stream().noneMatch(s -> s.contains(asset.toString()) && s.startsWith("quarantine/")));
        assertEquals(0L, count("moderation_vault", asset));
    }

    @Test
    void inertInProxyModeAndOutsideEnforce() {
        media.getServing().setCdnMode("PROXY");
        assertFalse(vault.enabled());
        assertEquals(0, vault.seal(asset));
        assertTrue(bucket.has(k("media", "feed.webp")));
        media.getServing().setCdnMode("BUCKET");
        props.setMode(WorkflowMode.SHADOW);
        assertFalse(vault.enabled(), "SHADOW never hides anything");
        assertEquals(0, vault.seal(asset));
        assertEquals(0, vault.reconcile(10));
    }
}

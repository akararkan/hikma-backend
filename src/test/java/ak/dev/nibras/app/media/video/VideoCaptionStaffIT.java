package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.audit.service.AuditLogService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BF3 / RBAC: staff (ADMIN) caption MODERATION on any video — view and take down only, reason required, audited — and the caption-aware
 * HLS master built from the real caption table. Runs on the local Postgres in a transaction that is rolled back.
 */
class VideoCaptionStaffIT {

    static final String VTT = "WEBVTT\n\n00:00.000 --> 00:02.000\nسڵاو Hello\n";

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    final UUID video = UUID.randomUUID(), owner = UUID.randomUUID(), staff = UUID.randomUUID();
    final Map<String, byte[]> bucket = new HashMap<>();
    S3StorageService storage;
    AuditLogService audit;
    VideoCaptionService svc;

    @BeforeEach
    void setUp() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            Integer n = jdbc.getJdbcTemplate().queryForObject(
                    "SELECT count(*) FROM information_schema.tables WHERE table_name IN ('media_videos','media_video_captions')", Integer.class);
            Assumptions.assumeTrue(n != null && n == 2, "video caption schema not applied");
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        jdbc.update("""
                INSERT INTO media_videos (id, owner_id, status, processing_version, config_hash, duration_ms, hls_master_key)
                VALUES (:v, :o, 'READY', 1, 'it', 4000, :m)
                """, new MapSqlParameterSource("v", video).addValue("o", owner).addValue("m", "videos/" + video + "/v1/hls/master.m3u8"));
        storage = mock(S3StorageService.class);
        when(storage.putBytes(any(), anyString(), anyString())).thenAnswer(i -> { bucket.put(i.getArgument(1), i.getArgument(0)); return i.getArgument(1); });
        doAnswer(i -> { bucket.remove((String) i.getArgument(0)); return null; }).when(storage).delete(anyString());
        when(storage.getObject(anyString())).thenAnswer(i -> new S3StorageService.S3ObjectStream(
                new ByteArrayInputStream(bucket.get((String) i.getArgument(0))), "text/vtt", bucket.get((String) i.getArgument(0)).length));
        when(storage.getPublicUrl(anyString())).thenAnswer(i -> "/api/v1/media/" + i.getArgument(0));
        audit = mock(AuditLogService.class);
        svc = new VideoCaptionService(jdbc, new VideoStore(jdbc), id -> false, storage);
        svc.setAuditLog(audit);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test @DisplayName("staff list / read / take down on someone else's video; reason required; every change audited; staff cannot write")
    void staffFlow() throws Exception {
        svc.put(owner, video, "ckb", VTT, null);
        var list = svc.staffList(video);
        assertThat(list).singleElement().satisfies(t -> {
            assertThat(t.language()).isEqualTo("ckb");
            assertThat(t.writtenByOwner()).isTrue();
            assertThat(t.createdBy()).isEqualTo(owner);
        });
        assertThat(new String(svc.staffOpen(video, "ckb").readAllBytes(), StandardCharsets.UTF_8)).contains("Hello");

        // reason is mandatory for a takedown — nothing changes without one
        for (String bad : new String[]{null, "", "  ", "ab"}) {
            assertThrows(BadRequestException.class, () -> svc.staffDelete(staff, video, "ckb", bad));
        }
        verifyNoInteractions(audit);
        assertThat(bucket).hasSize(1);

        // staff can NOT write or replace a track: the service has no such method (editing is author-only)
        assertThat(java.util.Arrays.stream(VideoCaptionService.class.getMethods()).map(java.lang.reflect.Method::getName))
                .doesNotContain("staffPut");

        // delete: audited, idempotent (a second delete reports nothing removed and is not audited again)
        assertThat(svc.staffDelete(staff, video, "ckb", "abusive text")).isTrue();
        assertThat(svc.staffDelete(staff, video, "ckb", "abusive text")).isFalse();
        verify(audit, times(1)).record(eq(staff), any(), eq(AuditOperation.DELETE), eq("VIDEO_CAPTION"), eq(video), contains("abusive text"));
        assertThat(svc.staffList(video)).isEmpty();
        assertThat(bucket).isEmpty();

        assertThrows(ResourceNotFoundException.class, () -> svc.staffList(UUID.randomUUID()));
        assertThrows(ResourceNotFoundException.class, () -> svc.staffOpen(video, "ckb"));
    }

    @Test @DisplayName("HLS: with tracks the master is API-served with subtitle renditions; without, the stored master as before")
    void hlsFromRealTable() {
        String stored = HlsMaster.build(java.util.List.of(new HlsMaster.Entry(480, "h264", 480, 854, 30, 900_000, 128_000, 800_000, true,
                "480/h264/playlist.m3u8")));
        bucket.put("videos/" + video + "/v1/hls/master.m3u8", stored.getBytes(StandardCharsets.UTF_8));
        MediaCdnRewriter cdn = mock(MediaCdnRewriter.class);
        when(cdn.rewrite(anyString())).thenAnswer(i -> i.getArgument(0));
        VideoHlsService hls = new VideoHlsService(jdbc, new VideoStore(jdbc), id -> false, storage, cdn, new VideoProperties(),
                "k".getBytes(StandardCharsets.UTF_8), Clock.systemUTC());
        VideoRow row = new VideoStore(jdbc).find(video).orElseThrow();

        // no tracks: the stored master's own URL, exactly as before (no API hop, no token)
        assertThat(hls.playbackUrl(row, true)).isEqualTo("/api/v1/media/videos/" + video + "/v1/hls/master.m3u8");
        svc.put(owner, video, "en", VTT, null);
        svc.put(owner, video, "ar", VTT, null);
        String url = hls.playbackUrl(row, true);
        assertThat(url).startsWith("/api/v1/media/videos/" + video + "/hls/master.m3u8?t=");
        assertThat(hls.playbackUrl(row, false)).isEqualTo("/api/v1/media/videos/" + video + "/hls/master.m3u8");

        String token = url.substring(url.indexOf("?t=") + 3);
        String master = hls.master(row, token);
        assertThat(master).contains("LANGUAGE=\"ar\"").contains("LANGUAGE=\"en\"")
                .contains("URI=\"/api/v1/media/videos/" + video + "/hls/subs/en.m3u8?t=" + token + "\"")
                .contains("/api/v1/media/videos/" + video + "/v1/hls/480/h264/playlist.m3u8")
                .contains("SUBTITLES=\"subs\"");
        assertThat(hls.subtitlePlaylist(row, "en", token)).contains("/api/v1/media/videos/" + video + "/hls/subs/en.vtt?t=" + token)
                .contains("#EXT-X-TARGETDURATION:4");
        assertThrows(ResourceNotFoundException.class, () -> hls.subtitlePlaylist(row, "kmr", token));
        assertThat(hls.requirePlayable(video, null, token).id()).isEqualTo(video);
        assertThrows(ResourceNotFoundException.class, () -> hls.requirePlayable(video, null, null));
    }

    @Test @DisplayName("the staff controller is ADMIN-only and exposes no write endpoint")
    void roles() {
        PreAuthorize p = VideoCaptionAdminController.class.getAnnotation(PreAuthorize.class);
        assertThat(p.value()).isEqualTo("hasRole('ADMIN')");
        assertThat(java.util.Arrays.stream(VideoCaptionAdminController.class.getDeclaredMethods())
                .anyMatch(m -> m.isAnnotationPresent(org.springframework.web.bind.annotation.PutMapping.class)
                        || m.isAnnotationPresent(org.springframework.web.bind.annotation.PatchMapping.class)
                        || m.isAnnotationPresent(org.springframework.web.bind.annotation.PostMapping.class))).isFalse();
    }
}

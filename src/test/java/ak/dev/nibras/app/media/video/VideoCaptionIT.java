package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** WebVTT caption tracks: validation, ownership, privacy (the video's visibility), storage, replacement and deletion. */
class VideoCaptionIT {

    static final String VTT = "WEBVTT\n\n00:00.000 --> 00:02.000\n<v Speaker>سڵاو <b>Hello</b> <00:01.000>world</v>\n";

    // ── validation (no database) ───────────────────────────────────────────

    @Test void validationAcceptsRealWebVttAndNormalizes() {
        assertThat(VideoCaptionService.validate("﻿" + VTT.replace("\n", "\r\n"))).startsWith("WEBVTT\n").doesNotContain("\r");
        assertThat(VideoCaptionService.validate("WEBVTT - Kurdish\n\nNOTE drafted\n\n1\n00:01.000 --> 00:02.000 align:start\n<c.yellowish>x</c>\n")).isNotBlank();
    }

    @Test void validationRefusesEverythingElse() {
        Map<String, String> bad = new LinkedHashMap<>();
        bad.put("", "CAPTION_EMPTY");
        bad.put("1\n00:00:01,000 --> 00:00:02,000\nSRT, not VTT\n", "CAPTION_NOT_WEBVTT");
        bad.put("WEBVTTX\n\n00:00.000 --> 00:01.000\nx", "CAPTION_NOT_WEBVTT");
        bad.put("WEBVTT\n\nno cues here", "CAPTION_NO_CUES");
        bad.put("WEBVTT\n\n00:00.000 --> 00:01.000\n<script>alert(1)</script>", "CAPTION_UNSAFE");
        bad.put("WEBVTT\n\n00:00.000 --> 00:01.000\n<img src=x onerror=y>", "CAPTION_UNSAFE");
        bad.put("WEBVTT\n\n00:00.000 --> 00:01.000\n<span>x</span>", "CAPTION_UNSAFE");
        bad.put("WEBVTT\n\n00:00.000 --> 00:01.000\njavascript:void(0)", "CAPTION_UNSAFE");
        bad.put("WEBVTT\n\n00:00.000 --> 00:01.000\n" + "x".repeat(VideoCaptionService.MAX_BYTES), "CAPTION_TOO_LARGE");
        bad.forEach((body, code) -> {
            BadRequestException e = assertThrows(BadRequestException.class, () -> VideoCaptionService.validate(body), code);
            assertThat(e.getErrorCode()).as(body.length() > 60 ? body.substring(0, 60) : body).isEqualTo(code);
        });
        assertThrows(BadRequestException.class, () -> VideoCaptionService.lang("fr"));
        assertThat(VideoCaptionService.lang("KU")).isEqualTo("ckb");
    }

    // ── flow on the real schema (rolled back) ──────────────────────────────

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test void putListReadReplaceDeleteWithPrivacy() throws Exception {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name = 'media_videos'", Integer.class);
            Assumptions.assumeTrue(n != null && n == 1, "video schema not applied");
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        jdbc.getJdbcTemplate().execute("""
                CREATE TABLE IF NOT EXISTS media_video_captions (video_id uuid NOT NULL REFERENCES media_videos (id) ON DELETE CASCADE,
                  language varchar(8) NOT NULL, label varchar(64), storage_key text NOT NULL, size_bytes integer NOT NULL,
                  source varchar(16) NOT NULL DEFAULT 'UPLOAD', created_by uuid, created_at timestamptz NOT NULL DEFAULT now(),
                  updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (video_id, language))""");
        UUID video = UUID.randomUUID(), owner = UUID.randomUUID(), stranger = UUID.randomUUID();
        jdbc.update("INSERT INTO media_videos (id, owner_id, status, processing_version, config_hash) VALUES (:v, :o, 'READY', 1, 'it')",
                new MapSqlParameterSource("v", video).addValue("o", owner));

        Map<String, byte[]> bucket = new HashMap<>();
        S3StorageService storage = mock(S3StorageService.class);
        when(storage.putBytes(any(), anyString(), anyString())).thenAnswer(i -> { bucket.put(i.getArgument(1), i.getArgument(0)); return i.getArgument(1); });
        doAnswer(i -> { bucket.remove((String) i.getArgument(0)); return null; }).when(storage).delete(anyString());
        when(storage.getObject(anyString())).thenAnswer(i -> new S3StorageService.S3ObjectStream(
                new ByteArrayInputStream(bucket.get((String) i.getArgument(0))), "text/vtt", bucket.get((String) i.getArgument(0)).length));
        boolean[] isPublic = {false};
        VideoExposureGate gate = id -> isPublic[0];
        VideoCaptionService svc = new VideoCaptionService(jdbc, new VideoStore(jdbc), gate, storage);

        assertThrows(ForbiddenException.class, () -> svc.put(stranger, video, "ckb", VTT, null));
        VideoCaptionService.CaptionView v = svc.put(owner, video, "ckb", VTT, null);
        assertThat(v.url()).isEqualTo("/api/v1/media/videos/" + video + "/captions/ckb");
        assertThat(v.label()).isEqualTo("کوردی (سۆرانی)");
        String key = bucket.keySet().iterator().next();
        assertThat(key).matches("videos/" + video + "/captions/ckb-[0-9a-f]{16}\\.vtt");   // unguessable, swept with the video

        // privacy: the owner can read; a stranger only once the video itself is public
        assertThat(new String(svc.open(owner, video, "ckb").readAllBytes(), StandardCharsets.UTF_8)).startsWith("WEBVTT");
        assertThrows(ResourceNotFoundException.class, () -> svc.list(stranger, video));
        assertThrows(ResourceNotFoundException.class, () -> svc.open(stranger, video, "ckb"));
        isPublic[0] = true;
        assertThat(svc.list(stranger, video)).extracting(VideoCaptionService.CaptionView::language).containsExactly("ckb");

        // replace: the old object is removed, one row per language
        svc.put(owner, video, "ckb", VTT + "\n00:03.000 --> 00:04.000\nmore\n", "Sorani");
        assertThat(bucket).hasSize(1).doesNotContainKey(key);
        assertThat(svc.tracks(video)).singleElement().extracting(VideoCaptionService.CaptionView::label).isEqualTo("Sorani");

        svc.put(owner, video, "en", VTT, null);
        svc.delete(owner, video, "ckb");
        assertThat(svc.tracks(video)).extracting(VideoCaptionService.CaptionView::language).containsExactly("en");
        assertThat(bucket).hasSize(1);
        assertThrows(ResourceNotFoundException.class, () -> svc.open(owner, video, "ckb"));
    }

    @Test void theProxyRefusesCaptionKeys() {
        assertThat(ak.dev.nibras.app.common.controller.MediaController.isCaptionKey("videos/" + UUID.randomUUID() + "/captions/ckb-ab.vtt")).isTrue();
        assertThat(ak.dev.nibras.app.common.controller.MediaController.isCaptionKey("videos/" + UUID.randomUUID() + "/v1/hls/master.m3u8")).isFalse();
    }
}

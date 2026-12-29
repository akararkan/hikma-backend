package ak.dev.nibras.app.media.video;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.multipart.MultipartException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The 30 MiB rule as arithmetic, and the stable error contract of spec §3.3 (acceptance #1, #2). */
class VideoLimitsAndErrorsTest {

    private static final long MAX = 31_457_280L;

    @Test @DisplayName("#1 exactly 31,457,280 bytes is accepted; one byte more is rejected")
    void boundary() {
        assertThat(VideoLimits.within(MAX, MAX)).isTrue();
        assertThat(VideoLimits.within(MAX - 1, MAX)).isTrue();
        assertThat(VideoLimits.within(MAX + 1, MAX)).isFalse();
        assertThat(VideoLimits.exceeds(MAX, MAX)).isFalse();
        assertThat(VideoLimits.exceeds(MAX + 1, MAX)).isTrue();
        assertThat(VideoLimits.within(0, MAX)).isFalse();
        assertThat(VideoLimits.within(-5, MAX)).isFalse();
        assertThat(VideoLimits.DEFAULT_MAX_BYTES).isEqualTo(30L * 1024 * 1024);
    }

    @Test @DisplayName("the configured default is 30 MiB and a per-use-case override wins")
    void configDefaults() {
        VideoProperties p = VideoProperties.defaults();
        assertThat(p.getLimits().getMaxUploadBytes()).isEqualTo(MAX);
        assertThat(p.maxUploadBytesFor("reel")).isEqualTo(MAX);
        p.getUseCases().get("chat").setMaxUploadBytes(10_000_000L);
        assertThat(p.maxUploadBytesFor("chat")).isEqualTo(10_000_000L);
        assertThat(p.maxUploadBytesFor("CHAT")).isEqualTo(10_000_000L);
        assertThat(p.maxUploadBytesFor("unknown-use-case")).isEqualTo(MAX);
        assertThat(p.maxDurationSFor("story")).isEqualTo(60);
        assertThat(p.singleRenditionFor("chat")).isTrue();
        assertThat(p.singleRenditionFor("reel")).isFalse();
    }

    @Test
    void humanReadableSize() {
        assertThat(VideoLimits.humanMb(MAX)).isEqualTo("30 MB");
        assertThat(VideoLimits.humanMb(10L * 1024 * 1024)).isEqualTo("10 MB");
        assertThat(VideoLimits.humanMb(15L * 1024 * 1024 + 524_288)).isEqualTo("15.5 MB");
    }

    @Test
    void videoDetectionByMimeOrExtension() {
        assertThat(VideoLimits.looksLikeVideo("video/mp4", null)).isTrue();
        assertThat(VideoLimits.looksLikeVideo("application/octet-stream", "clip.MOV")).isTrue();
        assertThat(VideoLimits.looksLikeVideo("image/png", "x.png")).isFalse();
        assertThat(VideoLimits.looksLikeVideo(null, null)).isFalse();
        assertThat(VideoLimits.useCaseOfSurface("STORY", false)).isEqualTo("story");
        assertThat(VideoLimits.useCaseOfSurface("CHAT_MEDIA", false)).isEqualTo("chat");
        assertThat(VideoLimits.useCaseOfSurface("POST_MEDIA", true)).isEqualTo("reel");
        assertThat(VideoLimits.useCaseOfSurface("RESEARCH_MEDIA", false)).isEqualTo("research");
    }

    @Test @DisplayName("#2 the 413 body is exactly the contract of §3.3")
    void errorBodyContract() throws Exception {
        VideoRejectedException ex = VideoRejectedException.tooLarge(MAX, 45_678_901L);
        assertThat(ex.getStatus().value()).isEqualTo(413);
        ObjectMapper m = new ObjectMapper();
        JsonNode body = m.readTree(m.writeValueAsString(ex.body("en")));
        JsonNode e = body.path("error");
        assertThat(e.path("code").asText()).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(e.path("message").asText()).isEqualTo("Video is too large. The maximum size is 30 MB.");
        assertThat(e.path("i18nKey").asText()).isEqualTo("video.upload.too_large");
        assertThat(e.path("maxBytes").asLong()).isEqualTo(31_457_280L);
        assertThat(e.path("receivedBytes").asLong()).isEqualTo(45_678_901L);
        assertThat(body.size()).isEqualTo(1);
        assertThat(e.size()).isEqualTo(5);
    }

    @Test @DisplayName("the message is localised: English, Arabic, Sorani, Kurmanji (drafts, native review pending)")
    void localisation() {
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "en", MAX, null)).isEqualTo("Video is too large. The maximum size is 30 MB.");
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "ar", MAX, null)).contains("حجم الفيديو كبير جدًا").contains("30 MB");
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "ckb", MAX, null)).contains("قەبارەی ڤیدیۆکە زۆر گەورەیە");
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "kmr", MAX, null)).contains("Mezinahiya vîdyoyê pir mezin e");
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "ar-IQ,ar;q=0.9", MAX, null)).contains("حجم الفيديو");
        assertThat(VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "fr", MAX, null)).startsWith("Video is too large");
        // a code without a Sorani draft falls back to English rather than inventing text
        assertThat(VideoMessages.text(VideoErrorCode.INVALID_VIDEO, "ckb", MAX, null)).startsWith("This file is not a valid video");
        for (VideoErrorCode c : VideoErrorCode.values()) assertThat(c.i18nKey()).startsWith("video.upload.");
    }

    @Test @DisplayName("the HTTP status of every code")
    void statuses() {
        assertThat(VideoErrorCode.VIDEO_TOO_LARGE.status().value()).isEqualTo(413);
        assertThat(VideoErrorCode.SIZE_MISMATCH.status().value()).isEqualTo(400);
        assertThat(VideoErrorCode.UNSUPPORTED_FORMAT.status().value()).isEqualTo(415);
        assertThat(VideoErrorCode.INVALID_VIDEO.status().value()).isEqualTo(422);
        assertThat(VideoErrorCode.DURATION_TOO_LONG.status().value()).isEqualTo(422);
    }

    @Test @DisplayName("the resolver writes the contract body and finds the exception inside a MultipartException")
    void resolverWritesBody() throws Exception {
        VideoErrorAdvice advice = new VideoErrorAdvice(new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/posts");
        req.addHeader("Accept-Language", "ar");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MultipartException wrapped = new MultipartException("parse failed", VideoRejectedException.tooLarge(MAX, MAX + 1));
        assertThat(advice.resolveException(req, res, null, wrapped)).isNotNull();
        assertThat(res.getStatus()).isEqualTo(413);
        JsonNode e = new ObjectMapper().readTree(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("error");
        assertThat(e.path("code").asText()).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(e.path("message").asText()).contains("حجم الفيديو");
        assertThat(e.path("receivedBytes").asLong()).isEqualTo(MAX + 1);
    }

    @Test @DisplayName("an exception that is not ours is left to the global handler")
    void resolverIgnoresOthers() {
        VideoErrorAdvice advice = new VideoErrorAdvice(new ObjectMapper());
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(advice.resolveException(new MockHttpServletRequest(), res, null, new MultipartException("something else"))).isNull();
        assertThat(advice.resolveException(new MockHttpServletRequest(), res, null, new IllegalStateException("x"))).isNull();
        assertThat(res.getStatus()).isEqualTo(200);
    }

    /** A multipart POST that claims {@code length} bytes without actually allocating them. */
    private static MockHttpServletRequest withLength(long length) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/posts") {
            @Override public long getContentLengthLong() { return length; }
        };
        r.setContentType("multipart/form-data; boundary=x");
        return r;
    }

    @Test @DisplayName("multipart pre-check: an oversize Content-Length with the video hint is refused without reading the body")
    void multipartFilter() throws Exception {
        VideoProperties p = VideoProperties.defaults();
        VideoUploadSizeFilter f = new VideoUploadSizeFilter(p, new ObjectMapper());
        MockHttpServletRequest req = withLength(MAX + p.getLimits().getMultipartOverheadBytes() + 1);
        req.addHeader(VideoUploadSizeFilter.KIND_HEADER, "video");
        MockHttpServletResponse res = new MockHttpServletResponse();
        final boolean[] chained = {false};
        f.doFilter(req, res, (a, b) -> chained[0] = true);
        assertThat(res.getStatus()).isEqualTo(413);
        assertThat(chained[0]).isFalse();
        assertThat(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("VIDEO_TOO_LARGE").contains("video.upload.too_large");

        // within limit + overhead: passes through to the exact post-parse check
        MockHttpServletRequest ok = withLength(MAX);
        ok.addHeader(VideoUploadSizeFilter.KIND_HEADER, "video");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        final boolean[] chained2 = {false};
        f.doFilter(ok, res2, (a, b) -> chained2[0] = true);
        assertThat(chained2[0]).isTrue();

        // no hint: the filter cannot know the part is a video and stays out of the way
        MockHttpServletRequest nohint = withLength(MAX * 5);
        final boolean[] chained3 = {false};
        f.doFilter(nohint, new MockHttpServletResponse(), (a, b) -> chained3[0] = true);
        assertThat(chained3[0]).isTrue();
    }

    @Test @DisplayName("the filter is inert when enforcement is switched off (legacy behaviour)")
    void filterOff() throws Exception {
        VideoProperties p = VideoProperties.defaults();
        p.getLimits().setEnforce(false);
        VideoUploadSizeFilter f = new VideoUploadSizeFilter(p, new ObjectMapper());
        MockHttpServletRequest req = withLength(MAX * 9);
        req.addHeader(VideoUploadSizeFilter.KIND_HEADER, "video");
        final boolean[] chained = {false};
        f.doFilter(req, new MockHttpServletResponse(), (a, b) -> chained[0] = true);
        assertThat(chained[0]).isTrue();
    }

    @Test
    void configValidation() {
        VideoProperties p = VideoProperties.defaults();
        p.validate();
        p.setMode("BOGUS");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, p::validate);
        VideoProperties q = VideoProperties.defaults();
        q.getQuality().getH264().setCrf(30);                 // outside min..max
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, q::validate);
        assertThat(VideoProperties.defaults().configHash()).hasSize(16).isEqualTo(VideoProperties.defaults().configHash());
        VideoProperties r = VideoProperties.defaults();
        r.getQuality().getTargets().put("r1080", 96.0);
        assertThat(r.configHash()).isNotEqualTo(VideoProperties.defaults().configHash());
        UUID u = UUID.randomUUID();
        assertThat(VideoProperties.defaults().inRollout(u)).isFalse();          // mode OFF
    }

    @Test
    void rolloutIsStickyPerOwner() {
        VideoProperties p = VideoProperties.defaults();
        p.setMode("SHADOW");
        p.setRolloutPercent(30);
        int in = 0;
        for (int i = 0; i < 1000; i++) {
            UUID u = UUID.randomUUID();
            boolean a = p.inRollout(u);
            assertThat(p.inRollout(u)).isEqualTo(a);
            if (a) in++;
        }
        assertThat(in).isBetween(200, 400);
        p.setRolloutPercent(0);
        assertThat(p.inRollout(UUID.randomUUID())).isFalse();
        p.setRolloutPercent(100);
        assertThat(p.inRollout(UUID.randomUUID())).isTrue();
    }
}

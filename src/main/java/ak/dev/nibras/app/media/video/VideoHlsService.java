package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BF3: captions inside HLS (spec §9 caption hooks, delivered to the player). When a video has WebVTT tracks, its master
 * playlist is served by the API instead of straight from storage, with one {@code #EXT-X-MEDIA:TYPE=SUBTITLES} rendition
 * per language (ckb, kmr, ar, en) and {@code SUBTITLES="subs"} on every variant — so AVPlayer, ExoPlayer, Safari and
 * hls.js show a caption menu with no client code.
 *
 * <p>Privacy: caption files stay private (the proxy refuses {@code /captions/} keys). The master, the subtitle playlists
 * and the VTT bodies are readable only when the video is public, by the owner, or with a short-lived playback token
 * ({@code ?t=}) the API issues to someone it already let watch the video — native players cannot send an
 * {@code Authorization} header, so the token is what makes a not-yet-public video playable for its owner. The video
 * renditions themselves are unchanged: same keys, same proxy, same exposure gate.</p>
 */
@Slf4j
@Service
public class VideoHlsService {

    public static final String API_BASE = "/api/v1/media/videos/";

    /** One stored caption track. */
    public record Track(String language, String label, String storageKey) { }

    private final NamedParameterJdbcTemplate jdbc;
    private final VideoStore videos;
    private final VideoExposureGate gate;
    private final S3StorageService storage;
    private final MediaCdnRewriter cdn;
    private final VideoProperties props;
    private final byte[] secret;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public VideoHlsService(NamedParameterJdbcTemplate jdbc, VideoStore videos, VideoExposureGate gate, S3StorageService storage,
                           MediaCdnRewriter cdn, VideoProperties props, MediaProperties mediaProps) {
        this(jdbc, videos, gate, storage, cdn, props, resolveSecret(props, mediaProps), Clock.systemUTC());
    }

    VideoHlsService(NamedParameterJdbcTemplate jdbc, VideoStore videos, VideoExposureGate gate, S3StorageService storage,
                    MediaCdnRewriter cdn, VideoProperties props, byte[] secret, Clock clock) {
        this.jdbc = jdbc; this.videos = videos; this.gate = gate; this.storage = storage; this.cdn = cdn; this.props = props;
        this.secret = secret; this.clock = clock;
    }

    private static byte[] resolveSecret(VideoProperties props, MediaProperties media) {
        String s = props.getHls().getPlaybackTokenSecret();
        if (s == null || s.isBlank()) s = media == null || media.getServing() == null ? null : media.getServing().getSigningSecret();
        if (s != null && !s.isBlank()) return s.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        log.warn("[VIDEO] no playback-token secret configured (nibras.video.hls.playback-token-secret): using a random per-process "
                + "secret — caption playback tokens will not verify on other instances");
        return b;
    }

    // ── tracks ───────────────────────────────────────────────────────────────

    public List<Track> tracks(UUID videoId) {
        return jdbc.query("SELECT language, label, storage_key FROM media_video_captions WHERE video_id = :v ORDER BY language",
                Map.of("v", videoId), (rs, i) -> new Track(rs.getString(1), rs.getString(2), rs.getString(3)));
    }

    public boolean hasTracks(UUID videoId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM media_video_captions WHERE video_id = :v", Map.of("v", videoId), Integer.class);
        return n != null && n > 0;
    }

    // ── playback tokens ─────────────────────────────────────────────────────

    /** {@code {exp}.{hmac(videoId|exp)}} — scoped to one video, valid for {@code playback-token-ttl-minutes}. */
    public String token(UUID videoId) {
        long exp = clock.instant().getEpochSecond() + Math.max(60, props.getHls().getPlaybackTokenTtlMinutes() * 60L);
        return exp + "." + hmac(videoId + "|" + exp);
    }

    public boolean verify(UUID videoId, String token) {
        if (token == null || videoId == null) return false;
        int dot = token.indexOf('.');
        if (dot <= 0) return false;
        long exp;
        try { exp = Long.parseLong(token.substring(0, dot)); } catch (NumberFormatException e) { return false; }
        if (clock.instant().getEpochSecond() > exp) return false;
        byte[] expected = hmac(videoId + "|" + exp).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, token.substring(dot + 1).getBytes(StandardCharsets.US_ASCII));
    }

    private String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("playback token signing failed", e);
        }
    }

    // ── access ───────────────────────────────────────────────────────────────

    /** Same rule as the caption endpoints, plus the token for players that cannot authenticate. 404 otherwise. */
    public VideoRow requirePlayable(UUID videoId, UUID viewerId, String token) {
        VideoRow v = videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        boolean owner = viewerId != null && v.ownerId().equals(viewerId);
        if (owner || gate.isPublic(videoId) || verify(videoId, token)) return v;
        throw new ResourceNotFoundException("Media", "id", videoId);
    }

    // ── URLs ────────────────────────────────────────────────────────────────

    public static String masterPath(UUID videoId) { return API_BASE + videoId + "/hls/master.m3u8"; }

    /**
     * The HLS URL a client should play. Without captions: the stored master, exactly as before. With captions: the
     * API-served master; a token is attached only when the video is not public (the owner watching their own upload).
     */
    public String playbackUrl(VideoRow v, boolean forOwnerNotPublic) {
        if (v.hlsMasterKey() == null) return null;
        if (!hasTracks(v.id())) return storage.getPublicUrl(v.hlsMasterKey());
        return forOwnerNotPublic ? masterPath(v.id()) + "?t=" + token(v.id()) : masterPath(v.id());
    }

    // ── documents ───────────────────────────────────────────────────────────

    /** The stored master with subtitle renditions added and its variant URIs made absolute. */
    public String master(VideoRow v, String token) {
        if (v.hlsMasterKey() == null) throw new ResourceNotFoundException("HLS", "video", v.id());
        String stored;
        try (InputStream in = storage.getObject(v.hlsMasterKey()).inputStream()) {
            stored = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new ResourceNotFoundException("HLS", "video", v.id());
        }
        String masterUrl = cdn.rewrite(storage.getPublicUrl(v.hlsMasterKey()));
        String base = masterUrl.substring(0, masterUrl.lastIndexOf('/') + 1);
        String q = token == null || token.isBlank() ? "" : "?t=" + token;
        List<HlsMaster.SubtitleTrack> subs = tracks(v.id()).stream()
                .map(t -> new HlsMaster.SubtitleTrack(t.language(), t.label(), API_BASE + v.id() + "/hls/subs/" + t.language() + ".m3u8" + q))
                .toList();
        return HlsMaster.withSubtitles(stored, subs, rel -> absolute(base, rel));
    }

    static String absolute(String base, String rel) {
        if (rel.startsWith("http://") || rel.startsWith("https://") || rel.startsWith("/")) return rel;
        return base + rel;
    }

    public String subtitlePlaylist(VideoRow v, String lang, String token) {
        String l = VideoCaptionService.lang(lang);
        if (tracks(v.id()).stream().noneMatch(t -> t.language().equals(l))) throw new ResourceNotFoundException("Captions", "language", l);
        String q = token == null || token.isBlank() ? "" : "?t=" + token;
        return HlsMaster.subtitlePlaylist(API_BASE + v.id() + "/hls/subs/" + l + ".vtt" + q, v.durationMs());
    }

    public InputStream vtt(VideoRow v, String lang) {
        String l = VideoCaptionService.lang(lang);
        Track t = tracks(v.id()).stream().filter(x -> x.language().equals(l)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Captions", "language", l));
        return storage.getObject(t.storageKey()).inputStream();
    }
}

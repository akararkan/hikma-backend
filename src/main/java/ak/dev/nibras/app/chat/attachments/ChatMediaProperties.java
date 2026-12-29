package ak.dev.nibras.app.chat.attachments;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Every limit, switch and default of the chat media / voice / location features
 * (Nibras_Chat_Voice_Files_Location_Groups_Prompt.md §2.5, §3, §4, §5, §6). Bound from
 * {@code nibras.chat.media.*}; the owner decides the numbers (spec §12), so none of them is a constant.
 *
 * <p>Each feature has its own flag so any one of them can be switched off without a deploy of code
 * (spec §14 stage 8: "rollback is a flag switch"). A switched-off feature answers 404
 * {@code CHAT_FEATURE_DISABLED}; nothing existing changes.</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.chat.media")
public class ChatMediaProperties {

    private Flags flags = new Flags();
    private Limits limits = new Limits();
    private Attachments attachments = new Attachments();
    private Voice voice = new Voice();
    private Location location = new Location();
    private LinkPreview linkPreview = new LinkPreview();

    @Getter @Setter
    public static class Flags {
        /** The attachment registry + upload API + membership-checked URLs. */
        private boolean attachments = true;
        private boolean voice = true;
        private boolean staticLocation = true;
        private boolean liveLocation = true;
        private boolean linkPreviews = true;
    }

    /** §2.5 defaults. Sizes are bytes. */
    @Getter @Setter
    public static class Limits {
        /** Voice message length (15 minutes). */
        private int voiceMaxSeconds = 900;
        /** A recording shorter than this is discarded as an accidental tap (§3.1). */
        private int voiceMinMillis = 1000;
        private int photosPerSend = 10;
        private long photoMaxBytes = 25L * 1024 * 1024;
        /** Follows the video rule (30 MiB) — kept equal to nibras.video.limits.max-upload-bytes. */
        private long videoMaxBytes = 31_457_280L;
        private long fileMaxBytes = 50L * 1024 * 1024;
        private long audioFileMaxBytes = 50L * 1024 * 1024;
        private int attachmentsPerMessage = 10;
        private int captionMaxChars = 1024;
        private int fileNameMaxChars = 120;
        /** Daily upload quota per user in bytes; 0 = unlimited (owner decision, §2.5). */
        private long dailyQuotaBytes = 0L;
    }

    @Getter @Setter
    public static class Attachments {
        /** Lifetime of a signed download URL (§2.4: 10 minutes). */
        private int urlTtlSeconds = 600;
        /**
         * {@code PROXY_SIGNED} — an HMAC-signed media-proxy URL (works with Range, honours
         * {@code media.serving.protected-prefixes}); {@code PRESIGNED} — a storage presigned GET.
         */
        private String urlMode = "PROXY_SIGNED";
        /** Also sign the {@code url}/{@code thumbnailUrl} of every media ref in message responses. */
        private boolean signMessageUrls = false;
        /**
         * What to do with a raw {@code storageKey} (no {@code attachmentId}) in a send request:
         * {@code ALLOW} (legacy), {@code OWNED_OR_UNKNOWN} (reject another user's asset; default),
         * {@code DENY} (every ref must be a READY attachment of the sender).
         */
        private String legacyRefs = "OWNED_OR_UNKNOWN";
        /** When true a file is never READY unless the malware engine actually answered CLEAN. */
        private boolean requireMalwareScan = false;
        /** A PROCESSING row older than this is re-driven by the sweeper. */
        private int processingStuckMinutes = 10;
        private int processingMaxAttempts = 3;
        /** Safety delay before a deleted attachment's stored object is removed (§2.4). */
        private int purgeDelayMinutes = 60;
        private int uploadsPerMinutePerUser = 20;
        private int uploadsPerMinutePerChat = 60;
        /** Open (UPLOADING) rows older than this are abandoned and cleaned up. */
        private int abandonedAfterHours = 24;
        private Archive archive = new Archive();
    }

    /** Zip-bomb limits (§4.3). Archives are inspected, never extracted for preview. */
    @Getter @Setter
    public static class Archive {
        private int maxEntries = 2000;
        private int maxNestingDepth = 2;
        /** Total bytes actually read while inspecting (not the declared sizes). */
        private long maxUncompressedBytes = 256L * 1024 * 1024;
        /** An entry bigger than {@code ratioFloorBytes} that expands more than this is a bomb. */
        private int maxEntryRatio = 100;
        private long ratioFloorBytes = 1024 * 1024;
    }

    @Getter @Setter
    public static class Voice {
        private int targetBitrateKbps = 48;
        private int sampleRateHz = 24000;
        private int waveformBuckets = 64;
        /** Peak (0..255) below which the recording counts as "no sound" (§3.1). */
        private int silencePeakThreshold = 6;
        private boolean normalizeLoudness = false;
        private int ffmpegTimeoutSeconds = 90;
        /** "Heard" notification to the sender (still gated by the read-receipt setting). */
        private boolean heardReceipts = true;
    }

    @Getter @Setter
    public static class Location {
        /** The only durations a live share may use (§6.1): 15 minutes, 1 hour, 8 hours. */
        private List<Integer> liveDurationsSeconds = new ArrayList<>(List.of(900, 3600, 28800));
        private int defaultLiveDurationSeconds = 3600;
        /** Server-side floor between two accepted updates of one session (§6.4: never faster than 10 s). */
        private int minUpdateIntervalSeconds = 10;
        /** Faster than this between two updates is a suspicious jump and the update is dropped (§6.6). */
        private double maxSpeedKmh = 1000.0;
        /** "Updated N min ago" turns grey after this long without an update (§6.4). */
        private int staleAfterSeconds = 120;
        /** The Redis position outlives the session end by this much, then disappears. */
        private int redisGraceSeconds = 60;
        /** Live location is refused in groups with more members than this (§6.4: default off above 50). */
        private int groupMaxMembers = 50;
        /** Accuracy worse than this (metres) is reported to the client as a warning (§6.3). */
        private int poorAccuracyMeters = 100;
        /** Rounded decimals for an "approximate" share — three is roughly 100 m (§6.6). */
        private int approximateDecimals = 3;
        /** Whether a final static point stays after a live share ends (§12 q5: default no). */
        private boolean keepFinalPoint = false;
        private int maxActiveSessionsPerUser = 20;
        /** Mock/spoofed location (client-reported): {@code ALLOW_UNVERIFIED} or {@code BLOCK}. */
        private String mockPolicy = "ALLOW_UNVERIFIED";
        /** How often the sweeper ends expired / revoked sessions. */
        private int sweepSeconds = 30;
    }

    @Getter @Setter
    public static class LinkPreview {
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 3000;
        private long maxBytes = 512 * 1024;
        private int maxRedirects = 3;
        private int cacheTtlSeconds = 86_400;
        private int negativeCacheSeconds = 600;
        /** Ports a preview may connect to. Anything else is refused. */
        private List<Integer> allowedPorts = new ArrayList<>(List.of(80, 443));
        private String userAgent = "NibrasLinkPreview/1.0";
        private int previewsPerMinutePerUser = 30;
    }

    @PostConstruct
    void validate() {
        if (limits.voiceMaxSeconds < 5) throw new IllegalStateException("nibras.chat.media.limits.voice-max-seconds must be ≥ 5");
        if (limits.attachmentsPerMessage < 1 || limits.photosPerSend < 1) throw new IllegalStateException("nibras.chat.media: attachment counts must be ≥ 1");
        if (location.liveDurationsSeconds.isEmpty() || !location.liveDurationsSeconds.contains(location.defaultLiveDurationSeconds)) {
            throw new IllegalStateException("nibras.chat.media.location.default-live-duration-seconds must be one of live-durations-seconds");
        }
        if (location.minUpdateIntervalSeconds < 1) throw new IllegalStateException("nibras.chat.media.location.min-update-interval-seconds must be ≥ 1");
        if (voice.waveformBuckets < 8 || voice.waveformBuckets > 256) throw new IllegalStateException("nibras.chat.media.voice.waveform-buckets must be 8..256");
        switch (attachments.legacyRefs) {
            case "ALLOW", "OWNED_OR_UNKNOWN", "DENY" -> { }
            default -> throw new IllegalStateException("nibras.chat.media.attachments.legacy-refs must be ALLOW | OWNED_OR_UNKNOWN | DENY");
        }
        switch (attachments.urlMode) {
            case "PROXY_SIGNED", "PRESIGNED" -> { }
            default -> throw new IllegalStateException("nibras.chat.media.attachments.url-mode must be PROXY_SIGNED | PRESIGNED");
        }
        if (!"ALLOW_UNVERIFIED".equals(location.mockPolicy) && !"BLOCK".equals(location.mockPolicy)) {
            throw new IllegalStateException("nibras.chat.media.location.mock-policy must be ALLOW_UNVERIFIED | BLOCK");
        }
    }
}

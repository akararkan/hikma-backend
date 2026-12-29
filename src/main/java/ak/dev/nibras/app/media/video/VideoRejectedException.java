package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.exception.AppException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A video upload refused by policy. It is an {@link AppException} (so every existing catch-and-rethrow in the ingest
 * code keeps working) that {@link VideoErrorAdvice} renders as the spec's stable body (§3.3), not the generic envelope.
 */
public class VideoRejectedException extends AppException {

    private final VideoErrorCode code;
    private final Long maxBytes;
    private final Long receivedBytes;
    private final String detail;

    public VideoRejectedException(VideoErrorCode code, Long maxBytes, Long receivedBytes, String detail) {
        super(VideoMessages.text(code, "en", maxBytes, detail), code.status(), code.name(), details(code, maxBytes, receivedBytes));
        this.code = code; this.maxBytes = maxBytes; this.receivedBytes = receivedBytes; this.detail = detail;
    }

    public static VideoRejectedException tooLarge(long maxBytes, long receivedBytes) {
        return new VideoRejectedException(VideoErrorCode.VIDEO_TOO_LARGE, maxBytes, receivedBytes, null);
    }

    public static VideoRejectedException sizeMismatch(long declared, long actual) {
        return new VideoRejectedException(VideoErrorCode.SIZE_MISMATCH, declared, actual, null);
    }

    private static Map<String, Object> details(VideoErrorCode c, Long max, Long got) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("i18nKey", c.i18nKey());
        if (max != null) m.put("maxBytes", max);
        if (got != null) m.put("receivedBytes", got);
        return m;
    }

    public VideoErrorCode videoCode() { return code; }
    public Long maxBytes() { return maxBytes; }
    public Long receivedBytes() { return receivedBytes; }
    public String detail() { return detail; }

    /** The exact JSON body of spec §3.3, localised to {@code lang}. */
    public Map<String, Object> body(String lang) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code.name());
        err.put("message", VideoMessages.text(code, lang, maxBytes, detail));
        err.put("i18nKey", code.i18nKey());
        if (maxBytes != null) err.put("maxBytes", maxBytes);
        if (receivedBytes != null) err.put("receivedBytes", receivedBytes);
        return Map.of("error", err);
    }
}

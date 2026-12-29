package ak.dev.nibras.app.media.video;

import org.springframework.http.HttpStatus;

/** Stable error codes of the video upload contract (spec §3.3) with their HTTP status and i18n key. */
public enum VideoErrorCode {
    VIDEO_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "video.upload.too_large"),
    SIZE_MISMATCH(HttpStatus.BAD_REQUEST, "video.upload.size_mismatch"),
    UNSUPPORTED_FORMAT(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "video.upload.unsupported_format"),
    INVALID_VIDEO(HttpStatus.UNPROCESSABLE_ENTITY, "video.upload.invalid"),
    DURATION_TOO_LONG(HttpStatus.UNPROCESSABLE_ENTITY, "video.upload.duration_too_long"),
    TARGET_UNREACHABLE(HttpStatus.UNPROCESSABLE_ENTITY, "video.upload.target_unreachable"),
    UPLOAD_MISSING(HttpStatus.CONFLICT, "video.upload.missing"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "video.upload.rate_limited");

    private final HttpStatus status;
    private final String i18nKey;

    VideoErrorCode(HttpStatus status, String i18nKey) { this.status = status; this.i18nKey = i18nKey; }

    public HttpStatus status() { return status; }
    public String i18nKey() { return i18nKey; }
}

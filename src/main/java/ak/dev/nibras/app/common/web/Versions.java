package ak.dev.nibras.app.common.web;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * Optimistic concurrency over HTTP. A single-item read returns the row's
 * version as {@code ETag: "7"} (and as {@code version} in the body); an edit
 * may send it back as {@code If-Match: "7"}. If someone else changed the item
 * in between, the edit is refused with 412 {@code VERSION_CONFLICT} instead of
 * silently overwriting their change. No {@code If-Match} means "last write
 * wins", which keeps existing clients working. The database enforces the same
 * rule on every save ({@code @Version}), which surfaces as 409.
 */
public final class Versions {

    private Versions() { }

    public static String etag(Long version) {
        return version == null ? null : "\"" + version + "\"";
    }

    /** {@code "7"}, {@code W/"7"} or {@code 7} → 7; absent or {@code *} → null (no check). */
    public static Long parseIfMatch(String header) {
        if (header == null || header.isBlank()) return null;
        String v = header.trim();
        if (v.equals("*")) return null;
        if (v.startsWith("W/")) v = v.substring(2);
        v = v.replace("\"", "").trim();
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new AppException("If-Match must be the ETag of the item (its version), e.g. \"3\".",
                    HttpStatus.BAD_REQUEST, "INVALID_IF_MATCH");
        }
    }

    /**
     * Posts (docs/post-actions/DESIGN.md): throws 409 {@code VERSION_CONFLICT} when the client's {@code If-Match} version is not the
     * stored one. A null {@code expected} (no header) is "last write wins"; a null {@code current} is version 0.
     */
    public static void requireOrConflict(Long expected, Long current) {
        if (expected == null) return;
        long now = current == null ? 0L : current;
        if (expected != now) {
            throw new AppException("This item was changed on another device. Reload it and apply your edit again.",
                    HttpStatus.CONFLICT, "VERSION_CONFLICT", Map.of("expectedVersion", expected, "currentVersion", now));
        }
    }

    /** Throws 412 when the client's version is not the stored one. */
    public static void require(Long expected, Long current) {
        if (expected == null) return;
        long now = current == null ? 0L : current;
        if (expected != now) {
            throw new AppException("This item was changed by someone else. Reload it and apply your edit again.",
                    HttpStatus.PRECONDITION_FAILED, "VERSION_CONFLICT",
                    Map.of("expectedVersion", expected, "currentVersion", now));
        }
    }
}

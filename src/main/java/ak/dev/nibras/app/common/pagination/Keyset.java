package ak.dev.nibras.app.common.pagination;

import ak.dev.nibras.app.common.exception.BadRequestException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

/**
 * An opaque position in a list ordered by {@code (time DESC, id DESC)} — the
 * keyset ("seek") pagination every new list endpoint uses.
 *
 * <p>Unlike {@code OFFSET}, the database jumps straight to the position through
 * an index on the same two columns, so page 500 costs what page 1 costs, and a
 * row inserted while someone scrolls never shifts the next page. The id breaks
 * ties between rows with the same timestamp, which a timestamp-only cursor
 * silently skips.</p>
 *
 * <p>On the wire it is a URL-safe base64 string; clients pass back exactly
 * what they received and never parse it.</p>
 */
public record Keyset(LocalDateTime time, UUID id) {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    public String encode() {
        String raw = time + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code null} or blank → first page ({@code null}). A malformed cursor is a 400, never a silent restart. */
    public static Keyset decode(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            if (bar < 0) throw new IllegalArgumentException("no separator");
            return new Keyset(LocalDateTime.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new BadRequestException("The cursor is not valid. Start again without one.", "INVALID_CURSOR");
        }
    }

    public static int clamp(Integer limit) {
        if (limit == null || limit <= 0) return DEFAULT_LIMIT;
        return Math.min(limit, MAX_LIMIT);
    }
}

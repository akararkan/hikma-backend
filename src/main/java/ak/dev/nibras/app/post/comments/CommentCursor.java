package ak.dev.nibras.app.post.comments;

import ak.dev.nibras.app.common.exception.AppException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * The comments cursor (docs/fixes/BRIEF.md §6): server-made, opaque to the app, base64url JSON
 * {@code {v:1, s:<sort>, h:<filter hash>, k:[…]}}. {@code k} is {@code [time, id]} for newest and oldest and
 * {@code [score, id]} for relevant, both as TEXT with full precision. A cursor for another sort or other filters,
 * or a damaged one, is {@code 400 INVALID_CURSOR}; the app then drops it and loads page 1.
 *
 * <p>Nothing in it is secret, and a hand-edited one can only move the reader inside a list they may already read,
 * so it is not signed.</p>
 */
public final class CommentCursor {

    public static final String INVALID_CURSOR = "INVALID_CURSOR";
    public static final String INVALID_PARAM = "INVALID_PARAM";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LEN = 512;

    public enum Sort { RELEVANT, NEWEST, OLDEST;
        public String key() { return name().toLowerCase(Locale.ROOT); }
    }
    public enum Scope { ALL, FOLLOWING, MINE;
        public String key() { return name().toLowerCase(Locale.ROOT); }
    }

    /** Where a page stopped. {@code a} is the time (ISO-8601) or the score (Double.toString), {@code id} the tie-break. */
    public record Key(String a, String id) {}

    private CommentCursor() {}

    public static AppException invalidCursor() {
        return new AppException("The cursor is not valid for this list. Reload the first page.", HttpStatus.BAD_REQUEST, INVALID_CURSOR);
    }

    /** Allow-list parse: unknown values are a 400, never a silent default (§6). Absent = the default. */
    public static Sort sort(String raw) {
        if (raw == null || raw.isBlank()) return Sort.RELEVANT;
        for (Sort s : Sort.values()) if (s.key().equals(raw.trim())) return s;
        throw new AppException("sort must be relevant, newest or oldest.", HttpStatus.BAD_REQUEST, INVALID_PARAM);
    }

    public static Scope scope(String raw) {
        if (raw == null || raw.isBlank()) return Scope.ALL;
        for (Scope s : Scope.values()) if (s.key().equals(raw.trim())) return s;
        throw new AppException("scope must be all, following or mine.", HttpStatus.BAD_REQUEST, INVALID_PARAM);
    }

    /** FNV-1a 32 of the canonical filter text, the same text the app's filterHash uses ("scope=…&from=&to="). */
    public static String hash(Scope scope) {
        String text = "scope=" + scope.key() + "&from=&to=";
        int h = 0x811c9dc5;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            h ^= cp;
            h *= 0x01000193;
            i += Character.charCount(cp);
        }
        return String.format("%08x", Integer.toUnsignedLong(h));
    }

    public static String encode(Sort sort, Scope scope, Key key) {
        ObjectNode o = JSON.createObjectNode();
        o.put("v", 1).put("s", sort.key()).put("h", hash(scope));
        ArrayNode k = o.putArray("k");
        k.add(key.a()).add(key.id());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(o.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** {@code null} for no cursor (page 1). Anything that does not match this sort and these filters is refused. */
    public static Key decode(String cursor, Sort sort, Scope scope) {
        if (cursor == null || cursor.isBlank()) return null;
        if (cursor.length() > MAX_LEN) throw invalidCursor();
        try {
            JsonNode o = JSON.readTree(new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8));
            if (o == null || !o.isObject() || o.path("v").asInt(-1) != 1) throw invalidCursor();
            if (!sort.key().equals(o.path("s").asText(null))) throw invalidCursor();
            if (!hash(scope).equals(o.path("h").asText(null))) throw invalidCursor();
            JsonNode k = o.path("k");
            if (!k.isArray() || k.size() != 2 || !k.get(0).isTextual() || !k.get(1).isTextual()) throw invalidCursor();
            Key key = new Key(k.get(0).asText(), k.get(1).asText());
            java.util.UUID.fromString(key.id());
            if (sort == Sort.RELEVANT) {
                double d = Double.parseDouble(key.a());
                if (!Double.isFinite(d)) throw invalidCursor();
            } else {
                java.time.Instant.parse(key.a());
            }
            return key;
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {                       // bad base64, JSON, uuid, number or time
            throw invalidCursor();
        }
    }

    static List<String> parts(Key k) { return List.of(k.a(), k.id()); }
}

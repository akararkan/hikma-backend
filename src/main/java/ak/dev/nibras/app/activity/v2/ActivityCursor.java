package ak.dev.nibras.app.activity.v2;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/**
 * The opaque keyset cursor (docs/activity/ACTIVITY_API.md, "Cursor and paging").
 *
 * <p>It carries the last row's time (Cassandra stores milliseconds), its tie-break id (the clustering id), the sort and
 * a hash of the filters, and is signed with an HMAC that also covers the caller's user id. A cursor that was changed,
 * that belongs to other filters or another sort, or that was minted for another user decodes to
 * {@code 400 INVALID_CURSOR}. Nothing in it is secret; the signature only stops tampering and mix-ups.</p>
 *
 * <p>Layout (51 bytes, base64url without padding): version, category ordinal, sort, time (8), tie id (16),
 * filter hash (8), HMAC-SHA256 truncated to 16 bytes.</p>
 *
 * <p>Version 2 (manage lists that merge two tables, docs/activity-manage/): the same body plus one {@code src} byte
 * (which table the last row came from), 52 bytes. A position with {@code src == 0} is always written as version 1, so
 * every cursor of the existing lists is byte-for-byte what it was.</p>
 */
@Slf4j
@Component
public class ActivityCursor {

    private static final byte VERSION = 1;
    private static final byte VERSION_SRC = 2;
    private static final int  BODY = 1 + 1 + 1 + 8 + 16 + 8;
    private static final int  BODY_SRC = BODY + 1;
    private static final int  MAC_LEN = 16;

    /**
     * Where a page stopped: the last row's time and tie-break id. {@code src} is the source table of that row in a list
     * that merges two (0 = the first or only one).
     */
    public record Position(Instant at, UUID tie, int src) {
        public Position {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(tie, "tie");
            if (src < 0 || src > 255) throw new IllegalArgumentException("src");
        }
        public Position(Instant at, UUID tie) { this(at, tie, 0); }
    }

    /** Sort values, as stored in the cursor's sort byte. */
    public static final int SORT_DESC = 0, SORT_ASC = 1, SORT_RELEVANT = 2;

    /**
     * The request filters a cursor is bound to. {@code from}/{@code to} are null when absent. {@code sort} is one of
     * {@link #SORT_DESC}, {@link #SORT_ASC}, {@link #SORT_RELEVANT}. For relevant ("Most engaged", reels and posts
     * only) a position's {@code at} carries the quantized score, not a time.
     */
    public record Filters(ActivityCategory category, String type, Instant from, Instant to, int sort) {
        public Filters(ActivityCategory category, String type, Instant from, Instant to, boolean asc) {
            this(category, type, from, to, asc ? SORT_ASC : SORT_DESC);
        }
        public boolean asc() { return sort == SORT_ASC; }
        public boolean relevant() { return sort == SORT_RELEVANT; }
    }

    private final byte[] key;

    public ActivityCursor(@Value("${app.activity.cursor-secret:${app.jwt.secret:}}") String secret) {
        byte[] k;
        if (secret == null || secret.isBlank()) {
            k = new byte[32];
            new SecureRandom().nextBytes(k);
            log.warn("[ACTIVITY] no cursor secret configured; cursors are valid for this process only");
        } else {
            // Domain separation: the JWT secret is only the seed, never used as-is for a second purpose.
            k = hmac(secret.getBytes(StandardCharsets.UTF_8), "nibras.activity.cursor.v1".getBytes(StandardCharsets.UTF_8));
        }
        this.key = k;
    }

    public String encode(UUID userId, Filters f, Position p) {
        boolean withSrc = p.src() != 0;
        int bodyLen = withSrc ? BODY_SRC : BODY;
        ByteBuffer b = ByteBuffer.allocate(bodyLen + MAC_LEN);
        b.put(withSrc ? VERSION_SRC : VERSION);
        b.put((byte) f.category().ordinal());
        b.put((byte) f.sort());
        b.putLong(p.at().toEpochMilli());
        b.putLong(p.tie().getMostSignificantBits());
        b.putLong(p.tie().getLeastSignificantBits());
        b.putLong(filterHash(f));
        if (withSrc) b.put((byte) p.src());
        byte[] body = Arrays.copyOf(b.array(), bodyLen);
        b.put(mac(userId, body));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b.array());
    }

    /** @return null for a null/blank cursor (first page); otherwise the position, or {@code INVALID_CURSOR}. */
    public Position decode(UUID userId, Filters f, String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(cursor.trim());
        } catch (IllegalArgumentException e) {
            throw ActivityErrors.invalidCursor();
        }
        boolean withSrc;
        if (raw.length == BODY + MAC_LEN) withSrc = false;
        else if (raw.length == BODY_SRC + MAC_LEN) withSrc = true;
        else throw ActivityErrors.invalidCursor();
        int bodyLen = withSrc ? BODY_SRC : BODY;
        byte[] body = Arrays.copyOf(raw, bodyLen);
        byte[] sig  = Arrays.copyOfRange(raw, bodyLen, bodyLen + MAC_LEN);
        if (!MessageDigest.isEqual(sig, mac(userId, body))) throw ActivityErrors.invalidCursor();

        ByteBuffer b = ByteBuffer.wrap(body);
        if (b.get() != (withSrc ? VERSION_SRC : VERSION)) throw ActivityErrors.invalidCursor();
        if (b.get() != (byte) f.category().ordinal()) throw ActivityErrors.invalidCursor();
        if (b.get() != (byte) f.sort()) throw ActivityErrors.invalidCursor();
        long at = b.getLong();
        UUID tie = new UUID(b.getLong(), b.getLong());
        if (b.getLong() != filterHash(f)) throw ActivityErrors.invalidCursor();
        int src = withSrc ? (b.get() & 0xFF) : 0;
        if (withSrc && src == 0) throw ActivityErrors.invalidCursor();     // version 2 always carries a non-zero source
        Instant t = Instant.ofEpochMilli(at);
        if (f.relevant()) return new Position(t, tie, src);               // a score, not a time: no window check
        // A position outside the requested window cannot have come from this list.
        if (f.from() != null && t.isBefore(f.from())) throw ActivityErrors.invalidCursor();
        if (f.to() != null && !t.isBefore(f.to())) throw ActivityErrors.invalidCursor();
        return new Position(t, tie, src);
    }

    static long filterHash(Filters f) {
        String canon = f.category().key() + '|' + (f.type() == null ? "" : f.type()) + '|'
                + (f.from() == null ? "" : f.from().toEpochMilli()) + '|'
                + (f.to() == null ? "" : f.to().toEpochMilli());
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(canon.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(d, 0, 8).getLong();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] mac(UUID userId, byte[] body) {
        byte[] msg = ByteBuffer.allocate(16 + body.length)
                .putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits())
                .put(body).array();
        return Arrays.copyOf(hmac(key, msg), MAC_LEN);
    }

    private static byte[] hmac(byte[] key, byte[] msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(msg);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}

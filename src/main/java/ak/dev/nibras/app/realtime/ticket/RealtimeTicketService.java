package ak.dev.nibras.app.realtime.ticket;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 * One-time realtime tickets (nibras-mobile docs/chat/BRIEF.md §15.2). A signed-in client asks for a ticket over
 * REST, then opens the stream with {@code ?ticket=}: the access token never travels in a URL (where access logs and
 * proxies keep it). A ticket is random (256 bits), lives 30 seconds, and works once. Redis holds only its SHA-256.
 */
@Service
public class RealtimeTicketService {

    public static final Duration TTL = Duration.ofSeconds(30);
    private static final String PREFIX = "rt:ticket:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;

    public RealtimeTicketService(StringRedisTemplate redis) { this.redis = redis; }

    /** A fresh ticket for this user. */
    public String issue(UUID userId) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        redis.opsForValue().set(PREFIX + hash(ticket), userId.toString(), TTL);
        return ticket;
    }

    /** The ticket's user, once; {@code null} when unknown, expired or already used. */
    public UUID redeem(String ticket) {
        if (ticket == null || ticket.length() < 32 || ticket.length() > 64) return null;
        String v = redis.opsForValue().getAndDelete(PREFIX + hash(ticket));
        if (v == null) return null;
        try { return UUID.fromString(v); } catch (IllegalArgumentException e) { return null; }
    }

    static String hash(String ticket) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ticket.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

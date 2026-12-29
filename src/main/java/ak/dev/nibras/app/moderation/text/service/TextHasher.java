package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * The keyed 16-byte hash of a text (HMAC-SHA-256 cut to 16 bytes, BRIEF 5.8). It lets staff see that the same text came again without being able
 * to read it or guess it from a dictionary: the key is a server secret ({@code app.moderation.text.hash-key}). With no key the key is random for
 * this run only (fine for development; the hashes then do not match after a restart). With a production profile and no key the server refuses to
 * start. Neither the key nor a hash is ever logged.
 */
@Slf4j
@Component
public class TextHasher {

    private final SecretKeySpec key;
    private final boolean ephemeral;

    public TextHasher(TextModProperties props, Environment env) {
        String k = props.getHashKey();
        if (k == null || k.isBlank()) {
            if (env != null && env.acceptsProfiles(Profiles.of("prod", "production")) && props.isEnabled()) {
                throw new IllegalStateException("app.moderation.text.hash-key must be set in production (MODERATION_TEXT_HASH_KEY)");
            }
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.key = new SecretKeySpec(random, "HmacSHA256");
            this.ephemeral = true;
            log.info("[MODTEXT] no hash key set: using a random key for this run");
        } else {
            this.key = new SecretKeySpec(k.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            this.ephemeral = false;
        }
    }

    /** For tests: a fixed key. */
    public static TextHasher withKey(String secret) {
        TextModProperties p = new TextModProperties();
        p.setHashKey(secret);
        return new TextHasher(p, null);
    }

    public boolean ephemeral() {
        return ephemeral;
    }

    /** 16 bytes; the surface is part of the input so the same words on two surfaces do not match. */
    public byte[] hash(String surface, String preparedText) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((surface == null ? "" : surface).getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return Arrays.copyOf(mac.doFinal((preparedText == null ? "" : preparedText).getBytes(StandardCharsets.UTF_8)), 16);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("hmac unavailable");
        }
    }
}

package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The wire shape of a policy (BRIEF 6.1) with a mapper of its own, so the answer does not depend on the application's Jackson settings
 * (the global one drops null fields; the apps expect {@code recommended}, {@code nextMin} and {@code minOs} to be present, null when unset).
 */
final class PolicyJson {

    private PolicyJson() { }

    static final ObjectMapper MAPPER = new ObjectMapper();

    /** The exact fields of section 6.1, in a fixed order. */
    static Map<String, Object> toMap(VersionPolicy p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("platform", p.platform());
        m.put("latest", p.latest());
        m.put("recommended", p.recommended());
        m.put("minSupported", p.minSupported());
        m.put("blocked", p.blocked());
        if (p.nextMin() == null) m.put("nextMin", null);
        else {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("version", p.nextMin().version());
            n.put("after", p.nextMin().after());
            m.put("nextMin", n);
        }
        m.put("minOs", p.minOs());
        m.put("rolloutPercent", p.rolloutPercent());
        m.put("requireVersionHeader", p.requireVersionHeader());
        Map<String, Object> notes = new LinkedHashMap<>();         // always ckb, ar, kmr, en: PostgreSQL's jsonb reorders keys, the answer must not depend on it
        for (String lang : AppVersions.LANGS) if (p.notes().containsKey(lang)) notes.put(lang, p.notes().get(lang));
        m.put("notes", notes);
        return m;
    }

    static String toJson(VersionPolicy p) {
        try {
            return MAPPER.writeValueAsString(toMap(p));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("policy is not serializable", e);
        }
    }

    /** Untyped parse (Map, List, String, Number, Boolean, null), the input form of {@link AppVersions#parsePolicy}. */
    static Object parseAny(String json) throws JsonProcessingException {
        return MAPPER.readValue(json, Object.class);
    }

    static Map<String, java.util.List<String>> parseNotes(String json) throws JsonProcessingException {
        return MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, java.util.List<String>>>() { });
    }

    /** A strong validator that is the same on every instance and after every restart: a quoted hash of the body bytes. */
    static String etag(String body) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return "\"" + HexFormat.of().formatHex(h, 0, 16) + "\"";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

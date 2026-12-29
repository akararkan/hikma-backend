package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.guest.api.GuestText;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Body of {@code POST /api/v1/public/reports}: {@code {targetKind, targetId, reason, details?, contactEmail?, website?}}.
 * Parsing is strict about shape (malformed JSON, oversize, unknown {@code targetKind} or {@code reason}: {@link Malformed}, answered 400) and
 * silent about everything else. {@code website} is the honeypot: a human never sees the field, so anything in it means a bot.
 * Nothing here logs and no message carries what the sender typed.
 */
public final class PublicReportRequest {

    public static final int MAX_BODY_BYTES = 8192;
    public static final int MAX_DETAILS = 1000;
    public static final int MAX_EMAIL = 254;
    public static final int MAX_TARGET_ID = 64;

    public enum Kind { POST, REEL, PROFILE, COMMENT }

    /** The request is not acceptable (400). The message is a constant. */
    public static final class Malformed extends RuntimeException {
        public Malformed() { super("bad request", null, false, false); }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    // local part up to 64 characters, at least one dot in the domain, no spaces, no angle brackets
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+'-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");

    public final boolean honeypot;
    public final Kind kind;
    public final String targetId;
    public final ReportReason reason;
    public final String details;
    public final String contactEmail;

    private PublicReportRequest(boolean honeypot, Kind kind, String targetId, ReportReason reason, String details, String contactEmail) {
        this.honeypot = honeypot;
        this.kind = kind;
        this.targetId = targetId;
        this.reason = reason;
        this.details = details;
        this.contactEmail = contactEmail;
    }

    public static PublicReportRequest parse(byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_BODY_BYTES) throw new Malformed();
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (IOException e) {
            throw new Malformed();
        }
        if (root == null || !root.isObject()) throw new Malformed();

        JsonNode web = root.get("website");
        if (web != null && !web.isNull() && !(web.isTextual() && web.asText().isBlank())) {
            return new PublicReportRequest(true, null, null, null, null, null);
        }

        Kind kind = switch (text(root, "targetKind", 16, true).toLowerCase(Locale.ROOT)) {
            case "post" -> Kind.POST;
            case "reel" -> Kind.REEL;
            case "profile" -> Kind.PROFILE;
            case "comment" -> Kind.COMMENT;
            default -> throw new Malformed();
        };
        String id = text(root, "targetId", MAX_TARGET_ID, true).strip();
        if (id.isEmpty()) throw new Malformed();
        ReportReason reason;
        try {
            reason = ReportReason.valueOf(text(root, "reason", 32, true).strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new Malformed();
        }
        String details = text(root, "details", MAX_DETAILS, false);
        String cleanDetails = details == null ? null : GuestText.body(details, MAX_DETAILS);
        if (cleanDetails != null && cleanDetails.isBlank()) cleanDetails = null;
        String email = text(root, "contactEmail", MAX_EMAIL, false);
        return new PublicReportRequest(false, kind, id, reason, cleanDetails, cleanEmail(email));
    }

    /** A string field; null when absent (optional) or JSON null; {@link Malformed} when it is not a string, is required but missing, or is longer than {@code max} code points. */
    private static String text(JsonNode root, String name, int max, boolean required) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            if (required) throw new Malformed();
            return null;
        }
        if (!n.isTextual()) throw new Malformed();
        String s = n.asText();
        if (s.codePointCount(0, s.length()) > max) throw new Malformed();
        return s;
    }

    /** Kept only when well-formed; control characters and bidi marks are removed first. */
    static String cleanEmail(String raw) {
        if (raw == null) return null;
        String s = GuestText.line(raw, MAX_EMAIL);
        if (s == null || s.isBlank() || s.length() > MAX_EMAIL || s.contains(" ")) return null;
        return EMAIL.matcher(s).matches() ? s : null;
    }
}

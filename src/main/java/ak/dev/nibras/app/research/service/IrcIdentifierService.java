package ak.dev.nibras.app.research.service;

import ak.dev.nibras.app.research.identifier.NibrasCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Issues the identifiers a research paper carries:
 * <ul>
 *   <li><b>Nibras code</b>: {@code NIBRAS-XXXX-XXXX-XXXX}, unique and permanent (see {@link NibrasCode}). It is
 *       sent as {@code ircId} on the wire, a name kept so the API does not change.</li>
 *   <li><b>Share URL</b>: the full public link, {@code {baseUrl}/r/{shareToken}}.</li>
 * </ul>
 */
@Service
@Slf4j
public class IrcIdentifierService {

    /** Base URL for share links and verification pages, e.g. https://irc.example.com */
    @Value("${nibras.base-url:${irc.base-url:https://nibras.example.com}}")
    private String baseUrl;


    // ── Nibras code ───────────────────────────────────────────────────────────

    /**
     * The paper's public code (owner, 2026-12-27: Nibras, not IRC, with room for trillions of papers).
     *
     * @param sequenceNumber globally unique number from the DB sequence {@code research_irc_seq}
     * @return e.g. {@code NIBRAS-APJH-DHCM-2N1E}
     */
    public String generateResearchCode(long sequenceNumber) {
        return NibrasCode.of(sequenceNumber);
    }

    // ── Share URL ─────────────────────────────────────────────────────────────

    /**
     * Builds the full public share URL for a paper.
     *
     * @param shareToken the 16-char token stored on the Research entity
     * @return e.g. {@code https://irc.example.com/r/abc123xyz456abcd}
     */
    public String buildShareUrl(String shareToken) {
        if (shareToken == null) return null;
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return base + "/r/" + shareToken;
    }

    /**
     * Generates a cryptographically random 16-char URL-safe share token.
     */
    public String generateShareToken() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

}

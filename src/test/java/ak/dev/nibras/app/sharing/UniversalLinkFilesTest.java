package ak.dev.nibras.app.sharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The universal-link files: the iOS file lists exactly the public web routes the app opens (guest mode Phase 7); Android is unchanged. */
class UniversalLinkFilesTest {

    private final ShareProperties props = new ShareProperties();
    private final LinkLandingController c = new LinkLandingController(null, null, props, null, null);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aasaListsTheOpenablePublicRoutesAndNothingElse() throws Exception {
        ResponseEntity<Map<String, Object>> r = c.aasa();
        assertThat(r.getHeaders().getContentType().toString()).isEqualTo("application/json");
        JsonNode root = json.readTree(json.writeValueAsString(r.getBody()));
        JsonNode d = root.at("/applinks/details/0");
        assertThat(d.get("appIDs")).hasSize(1);
        assertThat(d.get("appIDs").get(0).asText()).isEqualTo("TEAMID0000.com.ika.mobile");        // placeholders as today, from the properties
        List<String> paths = new ArrayList<>();
        d.get("components").forEach(n -> { assertThat(n.fieldNames()).toIterable().containsExactly("/"); paths.add(n.get("/").asText()); });
        assertThat(paths).containsExactlyInAnyOrder("/reels/*", "/p/*", "/r/*", "/u/*", "/tags/*", "/posts/*", "/about", "/help", "/terms", "/privacy");
        // never an account-only route
        for (String p : paths) assertThat(p).doesNotStartWith("/settings").doesNotStartWith("/messages").doesNotStartWith("/notifications")
                .doesNotStartWith("/create").doesNotStartWith("/activity").doesNotStartWith("/saved").doesNotStartWith("/admin").doesNotStartWith("/api");
        assertThat(root.at("/applinks/apps").isMissingNode() || root.at("/applinks/apps").size() == 0).isTrue();
    }

    @Test
    void theTeamAndBundleIdsComeFromTheProperties() throws Exception {
        props.getIos().setTeamId("ABCDE12345");
        props.getIos().setBundleId("org.example.app");
        JsonNode d = json.readTree(json.writeValueAsString(c.aasa().getBody())).at("/applinks/details/0");
        assertThat(d.get("appIDs").get(0).asText()).isEqualTo("ABCDE12345.org.example.app");
    }

    @Test
    void assetLinksAreUnchanged() throws Exception {
        JsonNode a = json.readTree(json.writeValueAsString(c.assetLinks().getBody()));
        assertThat(a).hasSize(1);
        assertThat(a.get(0).at("/relation/0").asText()).isEqualTo("delegate_permission/common.handle_all_urls");
        assertThat(a.get(0).at("/target/namespace").asText()).isEqualTo("android_app");
        assertThat(a.get(0).at("/target/package_name").asText()).isEqualTo("com.ika.mobile");
        assertThat(a.get(0).at("/target/sha256_cert_fingerprints")).hasSize(1);
    }
}

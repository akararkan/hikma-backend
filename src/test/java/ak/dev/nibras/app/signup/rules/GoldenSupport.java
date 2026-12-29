package ak.dev.nibras.app.signup.rules;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Loads golden.json (written by docs/signup/code/golden.ts) and small JSON helpers shared by the golden tests. */
final class GoldenSupport {

    private GoldenSupport() {
    }

    static JsonNode load(String resource) throws Exception {
        try (InputStream in = GoldenSupport.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing test resource " + resource);
            return new ObjectMapper().readTree(in);
        }
    }

    static JsonNode golden() throws Exception {
        return load("/signup/golden.json");
    }

    static List<String> strings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return out;
    }

    /** null for JSON null or a missing field. */
    static String textOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    static Integer intOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asInt();
    }
}

package ak.dev.nibras.app.moderation.safety;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for the {@code shieldgemma-ai} wrapper with the SAME contract (docs/moderation/SHIELDGEMMA2.md), whose
 * scores are keyed by the SHA-256 of the image bytes — so end-to-end tests can script "harmful" outcomes without a
 * single harmful image (spec §11.1). No model, no weights, no real content.
 */
final class StubShieldGemmaServer implements AutoCloseable {

    final HttpServer server;
    final String baseUrl;
    final Map<String, Map<String, Double>> scoresByHash = new ConcurrentHashMap<>();
    final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    final List<String> apiKeysSeen = new CopyOnWriteArrayList<>();
    final AtomicInteger calls = new AtomicInteger();
    volatile int forcedStatus = 0;           // 0 = normal
    volatile String forcedRetryAfter = null;
    volatile String forcedBody = null;
    volatile long delayMs = 0;
    volatile String expectedKey = null;
    /** Optional scripted scores by the global index of the image across all requests: {sexual, dangerous, violence}. */
    volatile java.util.function.IntFunction<double[]> sequence = null;
    final AtomicInteger imageIndex = new AtomicInteger();
    String revision = "rev-test-1";
    String policyHash = "sha256:policy-test";
    private final ObjectMapper mapper = new ObjectMapper();

    StubShieldGemmaServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/classify", ex -> {
            calls.incrementAndGet();
            String key = ex.getRequestHeaders().getFirst("X-API-Key");
            apiKeysSeen.add(key == null ? "" : key);
            byte[] in = ex.getRequestBody().readAllBytes();
            if (delayMs > 0) { try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { } }
            if (expectedKey != null && !expectedKey.equals(key)) { respond(ex, 401, "{\"detail\":\"bad key\"}"); return; }
            if (forcedStatus != 0) {
                if (forcedRetryAfter != null) ex.getResponseHeaders().add("Retry-After", forcedRetryAfter);
                respond(ex, forcedStatus, forcedBody == null ? "{\"detail\":\"forced\"}" : forcedBody);
                return;
            }
            JsonNode req = mapper.readTree(in);
            requests.add(req);
            List<String> policies = new ArrayList<>();
            req.path("policies").forEach(p -> policies.add(p.asText()));
            StringBuilder results = new StringBuilder();
            for (JsonNode img : req.path("images")) {
                byte[] bytes = Base64.getDecoder().decode(img.path("data").asText());
                Map<String, Double> sc = scoresByHash.getOrDefault(ImageInput.sha256Hex(bytes),
                        Map.of("sexually_explicit", 0.01, "dangerous_content", 0.01, "violence_gore", 0.01));
                int idx = imageIndex.getAndIncrement();
                if (sequence != null) {
                    double[] v = sequence.apply(idx);
                    sc = Map.of("sexually_explicit", v[0], "dangerous_content", v[1], "violence_gore", v[2]);
                }
                if (results.length() > 0) results.append(',');
                results.append("{\"scores\":{");
                boolean first = true;
                for (String p : policies) {
                    if (!first) results.append(',');
                    first = false;
                    results.append('"').append(p).append("\":").append(sc.getOrDefault(p, 0.01));
                }
                results.append("}}");
            }
            respond(ex, 200, "{\"results\":[" + results + "],\"model\":{\"name\":\"google/shieldgemma-2-4b-it\",\"revision\":\""
                    + revision + "\",\"policy_hash\":\"" + policyHash + "\"},\"processing_time_ms\":" + (10 * req.path("images").size()) + "}");
        });
        server.createContext("/health/model", ex -> respond(ex, 200,
                "{\"ready\":true,\"model\":{\"name\":\"google/shieldgemma-2-4b-it\",\"revision\":\"" + revision + "\",\"policy_hash\":\"" + policyHash + "\"}}"));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void score(byte[] image, double sexual, double dangerous, double violence) {
        scoresByHash.put(ImageInput.sha256Hex(image), Map.of("sexually_explicit", sexual, "dangerous_content", dangerous, "violence_gore", violence));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Override public void close() { server.stop(0); }
}

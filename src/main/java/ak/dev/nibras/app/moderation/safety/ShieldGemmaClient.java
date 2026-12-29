package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.client.ModerationCircuitBreaker;
import ak.dev.nibras.app.moderation.image.ImageUnscorableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Java side of the {@code shieldgemma-ai} wrapper's {@code /v1/classify} contract (docs/moderation/SHIELDGEMMA2.md).
 * A deliberate twin of {@code ImageModerationClient}: JDK HttpClient pinned to HTTP/1.1, hand-rolled retry, the
 * existing {@link ModerationCircuitBreaker}, the same split between "the file is bad" and "the model is down".
 *
 * <ul>
 *   <li><b>Bytes only.</b> The request carries Base64 image bytes and policy keys — never a URL (spec rule 3).</li>
 *   <li><b>Bulkhead.</b> At most {@code max-inflight} calls at once; a caller that cannot get a slot in
 *       {@code bulkhead-wait-ms} gets {@link ShieldGemmaUnavailableException} (retryable), and that is not a model
 *       failure so it does not feed the breaker.</li>
 *   <li><b>4xx</b> (except 401/429) → {@link ImageUnscorableException}, a breaker <i>success</i>. <b>503</b> →
 *       unavailable with {@code Retry-After}, no in-client retry (the queue's back-off is the right tempo).</li>
 *   <li>A response that lacks a requested category is treated as malformed (unavailable), never as score 0.</li>
 * </ul>
 */
@Slf4j
@Service
public class ShieldGemmaClient implements SafetyClassifier {

    public static final String NAME = "shieldgemma-2-4b-it";
    private static final String HEADER_API_KEY = "X-API-Key";

    private final ShieldGemmaProperties props;
    private final ObjectMapper mapper;

    private HttpClient http;
    private ModerationCircuitBreaker breaker;
    private Semaphore bulkhead;

    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong totalLatencyMs = new AtomicLong();
    private volatile Identity identity = new Identity(NAME, "unknown", null);
    private volatile String lastError;

    /** What the service said it is — ties every stored score to a model revision and policy text. */
    public record Identity(String name, String revision, String policyHash) {
        public boolean known() { return policyHash != null && !"unknown".equals(revision); }
    }

    public record Health(boolean up, boolean modelReady, Identity identity, String circuit, String error) {}

    public ShieldGemmaClient(ShieldGemmaProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @PostConstruct
    public void init() {
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(props.getConnectTimeoutMs())).build();
        breaker = new ModerationCircuitBreaker("shieldgemma", props.getCircuitWindow(),
                props.getCircuitFailureRatePercent(), props.getCircuitOpenMs());
        bulkhead = new Semaphore(Math.max(1, props.getMaxInflight()), true);
        if (props.isEnabled()) {
            log.info("[SAFETY] ShieldGemma client → {} (mode {}, inflight {}, timeout {}ms)",
                    props.getBaseUrl(), props.getMode(), props.getMaxInflight(), props.getImageTimeoutMs());
        }
    }

    @Override public String modelName() { return NAME; }

    @Override public Set<Category> categories() { return Set.of(Category.values()); }

    public Identity identity() { return identity; }
    public boolean circuitOpen() { return breaker.open(); }
    public String circuitState() { return breaker.state(); }

    @Override
    public ClassifierResult classifyImage(ImageInput image, Set<Category> wanted) {
        return classifyImages(List.of(image), wanted).get(0);
    }

    @Override
    public List<ClassifierResult> classifyImages(List<ImageInput> images, Set<Category> wanted) {
        if (images == null || images.isEmpty()) return List.of();
        List<ClassifierResult> out = new ArrayList<>(images.size());
        int chunk = Math.max(1, props.getMaxImagesPerRequest());
        for (int i = 0; i < images.size(); i += chunk) {
            out.addAll(callOnce(images.subList(i, Math.min(images.size(), i + chunk)), wanted));
        }
        return out;
    }

    // ── one request ─────────────────────────────────────────────────────

    private List<ClassifierResult> callOnce(List<ImageInput> images, Set<Category> wanted) {
        Set<Category> cats = wanted == null || wanted.isEmpty() ? categories() : wanted;
        ObjectNode body = mapper.createObjectNode();
        ArrayNode arr = body.putArray("images");
        for (ImageInput im : images) {
            ObjectNode n = arr.addObject();
            n.put("type", "base64");
            n.put("data", Base64.getEncoder().encodeToString(im.bytes()));
        }
        ArrayNode pol = body.putArray("policies");
        for (Category c : cats) pol.add(c.policyKey());

        JsonNode resp = exchange("POST", "/v1/classify", body);
        JsonNode results = resp.path("results");
        if (!results.isArray() || results.size() != images.size()) {
            throw malformed("expected %d results, got %s".formatted(images.size(), results.isArray() ? results.size() : "none"));
        }
        JsonNode model = resp.path("model");
        String name = model.path("name").asText(NAME);
        String revision = model.path("revision").asText("unknown");
        String policyHash = model.hasNonNull("policy_hash") ? model.get("policy_hash").asText() : null;
        identity = new Identity(name, revision, policyHash);
        long total = resp.path("processing_time_ms").asLong(0);

        List<ClassifierResult> out = new ArrayList<>(images.size());
        for (JsonNode r : results) {
            Map<Category, Double> scores = new EnumMap<>(Category.class);
            JsonNode s = r.path("scores");
            for (Category c : cats) {
                JsonNode v = s.get(c.policyKey());
                if (v == null || !v.isNumber()) throw malformed("missing score for " + c.policyKey());
                double d = v.asDouble();
                if (Double.isNaN(d) || d < 0 || d > 1) throw malformed("score out of range for " + c.policyKey());
                scores.put(c, d);
            }
            out.add(new ClassifierResult(name, revision, policyHash, scores,
                    total / Math.max(1, images.size()), Map.of("images", images.size())));
        }
        return out;
    }

    /** Liveness + readiness; never throws, never touches the breaker or counters. */
    public Health health() {
        try {
            JsonNode r = exchange("GET", "/health/model", null, true);
            JsonNode model = r.path("model");
            Identity id = new Identity(model.path("name").asText(NAME), model.path("revision").asText("unknown"),
                    model.hasNonNull("policy_hash") ? model.get("policy_hash").asText() : null);
            if (id.known()) identity = id;
            return new Health(true, r.path("ready").asBoolean(true), identity, breaker.state(), null);
        } catch (Exception ex) {
            return new Health(false, false, identity, breaker.state(), ex.getMessage());
        }
    }

    public Stats stats() {
        long n = calls.get();
        return new Stats(n, failures.get(), n == 0 ? 0 : Math.round((double) totalLatencyMs.get() / n),
                breaker.state(), identity, lastError);
    }

    public record Stats(long calls, long failures, long avgLatencyMs, String circuit, Identity identity, String lastError) {}

    // ── transport ───────────────────────────────────────────────────────

    private JsonNode exchange(String method, String path, ObjectNode body) { return exchange(method, path, body, false); }

    private JsonNode exchange(String method, String path, ObjectNode body, boolean diagnostic) {
        if (!diagnostic && !breaker.allowRequest()) {
            throw new ShieldGemmaUnavailableException("ShieldGemma circuit breaker open for " + path, 0);
        }
        boolean held = false;
        if (!diagnostic) {
            try {
                if (!bulkhead.tryAcquire(props.getBulkheadWaitMs(), TimeUnit.MILLISECONDS)) {
                    throw new ShieldGemmaUnavailableException("ShieldGemma bulkhead full (max-inflight=" + props.getMaxInflight() + ")", 5);
                }
                held = true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new ShieldGemmaUnavailableException("interrupted waiting for ShieldGemma slot", ie);
            }
        }
        try {
            return doExchange(method, path, body, diagnostic);
        } finally {
            if (held) bulkhead.release();
        }
    }

    private JsonNode doExchange(String method, String path, ObjectNode body, boolean diagnostic) {
        long timeout = diagnostic ? 3000 : props.getImageTimeoutMs();
        RuntimeException last = null;
        int attempts = Math.max(1, props.getMaxAttempts());
        for (int attempt = 1; attempt <= attempts; attempt++) {
            long started = System.currentTimeMillis();
            try {
                HttpRequest.Builder rb = HttpRequest.newBuilder().uri(URI.create(props.getBaseUrl() + path))
                        .timeout(Duration.ofMillis(timeout)).header("Content-Type", "application/json");
                if (props.getApiKey() != null && !props.getApiKey().isBlank()) rb.header(HEADER_API_KEY, props.getApiKey());
                if ("GET".equals(method)) rb.GET();
                else rb.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));

                HttpResponse<String> response = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                int code = response.statusCode();
                if (!diagnostic) {
                    calls.incrementAndGet();
                    totalLatencyMs.addAndGet(System.currentTimeMillis() - started);
                }
                if (code >= 200 && code < 300) {
                    if (!diagnostic) { breaker.recordSuccess(); lastError = null; }
                    return mapper.readTree(response.body());
                }
                if (!diagnostic && code == 503) {
                    // Overloaded / model not loaded: back off at the queue's pace; not a model failure.
                    int ra = parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null));
                    lastError = "HTTP 503";
                    throw new ShieldGemmaUnavailableException("ShieldGemma 503 (overloaded or loading)", ra);
                }
                if (!diagnostic && code >= 400 && code < 500 && code != 401 && code != 429) {
                    breaker.recordSuccess();   // the service answered; the FILE is the problem
                    throw new ImageUnscorableException("%s → HTTP %d: %s".formatted(path, code, truncate(response.body())));
                }
                if (!diagnostic) recordFailure("HTTP " + code);
                last = new ShieldGemmaUnavailableException("%s %s → HTTP %d: %s".formatted(method, path, code, truncate(response.body())), 0);
                if (code < 500 && code != 429) break;
            } catch (ImageUnscorableException | ShieldGemmaUnavailableException e) {
                throw e;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new ShieldGemmaUnavailableException("interrupted calling " + path, ie);
            } catch (Exception ex) {
                if (!diagnostic) {
                    calls.incrementAndGet();
                    totalLatencyMs.addAndGet(System.currentTimeMillis() - started);
                    recordFailure(ex.getClass().getSimpleName());
                }
                last = new ShieldGemmaUnavailableException("%s %s failed: %s".formatted(method, path, ex.getMessage()), ex);
            }
            if (attempt < attempts) sleep(props.getRetryBackoffMs());
        }
        throw last == null ? new ShieldGemmaUnavailableException("ShieldGemma call failed: " + path, 0) : last;
    }

    private ShieldGemmaUnavailableException malformed(String why) {
        recordFailure("malformed response");
        return new ShieldGemmaUnavailableException("ShieldGemma returned a malformed response: " + why, 0);
    }

    private void recordFailure(String why) {
        failures.incrementAndGet();
        breaker.recordFailure();
        lastError = why;
    }

    static int parseRetryAfter(String v) {
        if (v == null) return 0;
        try { return Math.max(0, Math.min(3600, Integer.parseInt(v.trim()))); } catch (NumberFormatException e) { return 0; }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}

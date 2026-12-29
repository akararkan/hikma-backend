package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Java side of {@code services/text-model} (BRIEF 6.4), on the JDK {@code HttpClient} like {@code ModerationInferenceClient} (no WebClient,
 * no Resilience4j). Header {@code X-Internal-Key}. ONE attempt per call, the budget is the request timeout; the guard is never retried. Every
 * failure (timeout, refused, 401/503, bad JSON, not ready) returns "no answer" so the pipeline fails open. The readiness answer is cached for a few
 * seconds so a service that is down costs one quick check, not a wait on every request.
 *
 * <p>Nothing about the text ever reaches a log or a metric here: only the class of an error and a status code.</p>
 */
@Slf4j
@Service
public class TextModelClient implements TextModel {

    static final String HEADER_KEY = "X-Internal-Key";
    static final long READY_TTL_MS = 5_000;
    static final Duration READY_TIMEOUT = Duration.ofMillis(300);

    private final TextModProperties props;
    private final ObjectMapper mapper;
    private final TextModMetrics metrics;
    private HttpClient http;

    private final AtomicReference<long[]> readyState = new AtomicReference<>(new long[]{0, 0});   // [checkedAtMs, ready 1/0]
    private volatile String version = "none";

    public TextModelClient(TextModProperties props, ObjectMapper mapper, TextModMetrics metrics) {
        this.props = props;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    @PostConstruct
    void init() {
        http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)          // uvicorn does not speak h2c: the same lesson as ModerationInferenceClient
                .connectTimeout(Duration.ofMillis(Math.max(50, props.getConnectTimeoutMs())))
                .build();
    }

    private HttpClient client() {
        if (http == null) init();
        return http;
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(props.getModelUrl().replaceAll("/+$", "") + path)).timeout(timeout)
                .header("Content-Type", "application/json");
        if (props.getInternalKey() != null && !props.getInternalKey().isEmpty()) b.header(HEADER_KEY, props.getInternalKey());
        return b;
    }

    @Override
    public boolean ready() {
        long now = System.currentTimeMillis();
        long[] st = readyState.get();
        if (st[0] != 0 && now - st[0] < READY_TTL_MS) return st[1] == 1;
        boolean ok = false;
        try {
            // The service refuses to start without a key of 32 characters, so a missing key can never be accepted: not ready, and no call is made.
            // The key is sent with the probe and a wrong one answers 401, so "the service is up" and "the service accepts us" are one answer.
            if (props.getInternalKey() == null || props.getInternalKey().isEmpty()) {
                metrics.count("model.fail", "why", "no_key");
                readyState.set(new long[]{now, 0});
                return false;
            }
            HttpResponse<String> r = client().send(request("/readyz", READY_TIMEOUT).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() == 401) metrics.count("model.fail", "why", "status_401");
            ok = r.statusCode() == 200 && mapper.readTree(r.body()).path("ready").asBoolean(false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("[MODTEXT] readiness check failed ({})", e.getClass().getSimpleName());
        }
        readyState.set(new long[]{now, ok ? 1 : 0});
        return ok;
    }

    private void markNotReady() {
        readyState.set(new long[]{System.currentTimeMillis(), 0});
    }

    @Override
    public List<Double> classify(List<String> pieces, Duration budget) {
        if (pieces == null || pieces.isEmpty() || pieces.size() > TextMod.MAX_CHUNKS) return null;
        long t0 = System.nanoTime();
        try {
            if (!ready()) {
                metrics.count("model.not_ready");
                return null;
            }
            ObjectNode body = mapper.createObjectNode();
            ArrayNode texts = body.putArray("texts");
            pieces.forEach(texts::add);
            HttpResponse<String> r = client().send(request("/v1/classify", budget).POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() != 200) {
                if (r.statusCode() == 503) markNotReady();
                metrics.count("model.fail", "why", "status_" + r.statusCode());
                return null;
            }
            JsonNode json = mapper.readTree(r.body());
            JsonNode results = json.path("results");
            if (!results.isArray() || results.size() != pieces.size()) {
                metrics.count("model.fail", "why", "shape");
                return null;
            }
            remember(json);
            List<Double> out = new ArrayList<>(pieces.size());
            for (JsonNode n : results) {
                JsonNode s = n == null || n.isNull() ? null : n.get("score");
                out.add(s != null && s.isNumber() && Double.isFinite(s.asDouble()) ? s.asDouble() : null);
            }
            metrics.modelLatency(Duration.ofNanos(System.nanoTime() - t0));
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            metrics.count("model.fail", "why", "interrupted");
            return null;
        } catch (java.net.http.HttpTimeoutException e) {
            metrics.count("model.fail", "why", "timeout");
            return null;
        } catch (Exception e) {
            metrics.count("model.fail", "why", "error");
            log.debug("[MODTEXT] classify failed ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public Optional<TextMod.Guard> guard(String text, Duration budget) {
        metrics.count("guard.calls");
        try {
            ObjectNode body = mapper.createObjectNode().put("text", text);
            HttpResponse<String> r = client().send(request("/v1/guard", budget).POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() != 200) {
                metrics.count("guard.fail");
                return Optional.empty();
            }
            JsonNode result = mapper.readTree(r.body()).path("result");
            String verdict = result.path("verdict").asText("");
            if (!(verdict.equals("safe") || verdict.equals("controversial") || verdict.equals("unsafe"))) {
                metrics.count("guard.fail");
                return Optional.empty();
            }
            List<String> cats = new ArrayList<>();
            for (JsonNode c : result.path("categories")) if (TextMod.GUARD_CATEGORIES.contains(c.asText())) cats.add(c.asText());
            return Optional.of(new TextMod.Guard(verdict, cats));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            metrics.count("guard.fail");
            return Optional.empty();
        } catch (Exception e) {
            metrics.count("guard.fail");
            log.debug("[MODTEXT] guard failed ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void remember(JsonNode json) {
        String m = json.path("model").asText("");
        String rev = json.path("revision").asText("");
        if (!m.isEmpty()) {
            String v = rev.isEmpty() ? m : m + "@" + rev.substring(0, Math.min(12, rev.length()));
            version = v.length() > 80 ? v.substring(v.length() - 80) : v;
        }
    }

    @Override
    public String modelVersion() {
        return version;
    }
}

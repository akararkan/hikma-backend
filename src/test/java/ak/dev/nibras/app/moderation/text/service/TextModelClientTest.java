package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The client against a throwaway HTTP server on loopback with a free port: the key header, one attempt, fail open, never a retry. */
class TextModelClientTest {

    private HttpServer server;
    private final AtomicInteger classifyCalls = new AtomicInteger(), guardCalls = new AtomicInteger(), readyCalls = new AtomicInteger();
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private volatile int classifyStatus = 200;
    private volatile long classifyDelayMs = 0;
    private volatile String classifyBody = "{\"results\":[{\"score\":0.4},{\"score\":null}],\"model\":\"m\",\"revision\":\"9\"}";
    private volatile String guardBody = "{\"result\":{\"verdict\":\"unsafe\",\"categories\":[\"violence\"]}}";
    private volatile boolean ready = true;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/readyz", ex -> {
            readyCalls.incrementAndGet();
            respond(ex, ready ? 200 : 503, "{\"ready\":" + ready + "}");
        });
        server.createContext("/v1/classify", ex -> {
            classifyCalls.incrementAndGet();
            keys.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Internal-Key")));
            try {
                Thread.sleep(classifyDelayMs);
            } catch (InterruptedException ignored) {
            }
            respond(ex, classifyStatus, classifyBody);
        });
        server.createContext("/v1/guard", ex -> {
            guardCalls.incrementAndGet();
            keys.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Internal-Key")));
            respond(ex, 200, guardBody);
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        ex.getRequestBody().readAllBytes();
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private TextModelClient client() {
        TextModProperties p = new TextModProperties();
        p.setModelUrl("http://127.0.0.1:" + server.getAddress().getPort());
        p.setInternalKey("secret-internal-key");
        return new TextModelClient(p, new ObjectMapper(), new TextModMetrics(new SimpleMeterRegistry()));
    }

    @Test
    void sendsTheInternalKeyAndReadsTheScoresWithOneNullForAPieceThatFailed() {
        TextModelClient c = client();
        List<Double> out = c.classify(List.of("one", "two"), Duration.ofSeconds(2));
        assertThat(out).containsExactly(0.4, null);
        assertThat(keys).containsExactly("secret-internal-key");
        assertThat(c.modelVersion()).isEqualTo("m@9");
        assertThat(classifyCalls).hasValue(1);
    }

    @Test
    void aSlowModelIsOneAttemptThenNullAndNeverRetried() {
        classifyDelayMs = 1500;
        TextModelClient c = client();
        long t0 = System.nanoTime();
        assertThat(c.classify(List.of("one", "two"), Duration.ofMillis(200))).isNull();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1200));
        assertThat(classifyCalls.get()).as("one attempt").isLessThanOrEqualTo(1);
    }

    @Test
    void anErrorStatusAndABadShapeAreNullAndA503MarksTheModelNotReady() {
        TextModelClient c = client();
        classifyStatus = 500;
        assertThat(c.classify(List.of("one", "two"), Duration.ofSeconds(1))).isNull();
        classifyStatus = 200;
        classifyBody = "{\"results\":[{\"score\":0.1}]}";                                // one answer for two pieces
        assertThat(c.classify(List.of("one", "two"), Duration.ofSeconds(1))).isNull();
        classifyBody = "not json";
        assertThat(c.classify(List.of("one", "two"), Duration.ofSeconds(1))).isNull();
        assertThat(classifyCalls).as("never a second try").hasValue(3);
    }

    @Test
    void notReadyMeansNoClassifyCallAtAll() {
        ready = false;
        TextModelClient c = client();
        assertThat(c.ready()).isFalse();
        assertThat(c.classify(List.of("one"), Duration.ofSeconds(1))).isNull();
        assertThat(classifyCalls).hasValue(0);
    }

    @Test
    void readinessIsCachedForAFewSeconds() {
        TextModelClient c = client();
        for (int i = 0; i < 5; i++) assertThat(c.ready()).isTrue();
        assertThat(readyCalls).hasValue(1);
    }

    @Test
    void aServerThatIsDownIsNullNotAnException() throws Exception {
        TextModelClient c = client();
        server.stop(0);
        assertThat(c.classify(List.of("one"), Duration.ofMillis(300))).isNull();
        assertThat(c.guard("text", Duration.ofMillis(300))).isEmpty();
        assertThat(c.ready()).isFalse();
    }

    @Test
    void theGuardAnswersOnceAndIsNotRetriedOnAnError() {
        TextModelClient c = client();
        var g = c.guard("some text", Duration.ofSeconds(1));
        assertThat(g).isPresent();
        assertThat(g.get().verdict()).isEqualTo("unsafe");
        assertThat(guardCalls).hasValue(1);
        guardBody = "{\"result\":{\"verdict\":\"mystery\"}}";
        assertThat(c.guard("some text", Duration.ofSeconds(1))).as("an unknown verdict is no answer").isEmpty();
        assertThat(guardCalls).hasValue(2);
    }

    @Test
    void tooManyPiecesAreRefusedWithoutACall() {
        TextModelClient c = client();
        assertThat(c.classify(java.util.Collections.nCopies(11, "x"), Duration.ofSeconds(1))).isNull();
        assertThat(c.classify(List.of(), Duration.ofSeconds(1))).isNull();
        assertThat(classifyCalls).hasValue(0);
    }

    // ───────────── review fix M12: "up" and "accepts our key" are one answer ─────────────

    @Test
    void aServiceThatRefusesOurKeyIsNotReady() {
        server.removeContext("/readyz");
        server.createContext("/readyz", ex -> {
            readyCalls.incrementAndGet();
            keys.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Internal-Key")));
            respond(ex, 401, "{\"error\":\"unauthorised\"}");
        });
        TextModelClient c = client();
        assertThat(c.ready()).isFalse();
        assertThat(keys).as("the probe carries the key, so the service can tell").containsExactly("secret-internal-key");
        assertThat(c.classify(List.of("one"), Duration.ofSeconds(1))).as("no call is made to a service that is not ready").isNull();
        assertThat(classifyCalls).hasValue(0);
    }

    @Test
    void aMissingKeyIsNeverReadyAndNothingIsSent() {
        TextModProperties p = new TextModProperties();
        p.setModelUrl("http://127.0.0.1:" + server.getAddress().getPort());
        p.setInternalKey("");
        TextModelClient c = new TextModelClient(p, new ObjectMapper(), new TextModMetrics(new SimpleMeterRegistry()));
        assertThat(c.ready()).isFalse();
        assertThat(readyCalls).hasValue(0);
        assertThat(c.classify(List.of("one"), Duration.ofSeconds(1))).isNull();
        assertThat(classifyCalls).hasValue(0);
    }
}

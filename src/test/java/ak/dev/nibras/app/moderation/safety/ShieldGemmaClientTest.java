package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.image.ImageUnscorableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** The client's contract against a stub with the wrapper's request/response shape (spec §3.1, §11.2 "Contract" / "Failure"). */
class ShieldGemmaClientTest {

    private StubShieldGemmaServer stub;
    private ShieldGemmaProperties props;
    private ShieldGemmaClient client;
    private static final byte[] IMG_A = "safe-synthetic-image-A".getBytes();
    private static final byte[] IMG_B = "safe-synthetic-image-B".getBytes();

    @BeforeEach
    void up() throws Exception {
        stub = new StubShieldGemmaServer();
        props = new ShieldGemmaProperties();
        props.setEnabled(true);
        props.setMode(SafetyMode.SHADOW);
        props.setBaseUrl(stub.baseUrl);
        props.setApiKey("test-key");
        props.setMaxAttempts(2);
        props.setRetryBackoffMs(5);
        props.setImageTimeoutMs(1500);
        props.setBulkheadWaitMs(200);
        client = new ShieldGemmaClient(props, new ObjectMapper());
        client.init();
    }

    @AfterEach
    void down() { stub.close(); }

    @Test
    void sendsBytesAndPolicyKeysOnlyNeverAUrl() {
        client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.values()));
        JsonNode req = stub.requests.get(0);
        assertEquals(1, req.path("images").size());
        JsonNode img = req.path("images").get(0);
        assertEquals("base64", img.path("type").asText());
        assertTrue(img.has("data"));
        assertFalse(img.has("url"), "the contract has no URL input mode (spec rule 3)");
        assertFalse(req.toString().contains("http"), "no URL may appear anywhere in the request");
        List<String> policies = new ArrayList<>();
        req.path("policies").forEach(p -> policies.add(p.asText()));
        assertEquals(Set.of("sexually_explicit", "dangerous_content", "violence_gore"), Set.copyOf(policies));
        assertEquals("test-key", stub.apiKeysSeen.get(0));
    }

    @Test
    void mapsScoresToCategoriesAndTiesThemToRevisionAndPolicyHash() {
        stub.score(IMG_A, 0.12, 0.34, 0.56);
        ClassifierResult r = client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.values()));
        assertEquals(0.12, r.scores().get(Category.SEXUAL), 1e-9);
        assertEquals(0.34, r.scores().get(Category.DANGEROUS), 1e-9);
        assertEquals(0.56, r.scores().get(Category.VIOLENCE), 1e-9);
        assertEquals("google/shieldgemma-2-4b-it", r.modelName());
        assertEquals("rev-test-1", r.modelVersion());
        assertEquals("sha256:policy-test", r.policyHash());
        assertTrue(client.identity().known());
        assertEquals("rev-test-1", client.identity().revision());
    }

    @Test
    void requestsOnlyTheWantedCategories() {
        ClassifierResult r = client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL));
        assertEquals(Set.of(Category.SEXUAL), r.scores().keySet());
    }

    @Test
    void batchesImagesAndKeepsOrder() {
        stub.score(IMG_A, 0.9, 0.0, 0.0);
        stub.score(IMG_B, 0.1, 0.0, 0.0);
        List<ClassifierResult> out = client.classifyImages(List.of(ImageInput.of(IMG_A, "a"), ImageInput.of(IMG_B, "b")), Set.of(Category.SEXUAL));
        assertEquals(2, out.size());
        assertEquals(0.9, out.get(0).scores().get(Category.SEXUAL), 1e-9);
        assertEquals(0.1, out.get(1).scores().get(Category.SEXUAL), 1e-9);
        assertEquals(1, stub.calls.get(), "one request for a batch within the limit");
    }

    @Test
    void largeBatchesAreChunkedToTheConfiguredMaximum() {
        props.setMaxImagesPerRequest(2);
        List<ImageInput> in = new ArrayList<>();
        for (int i = 0; i < 5; i++) in.add(ImageInput.of(("img" + i).getBytes(), "i" + i));
        assertEquals(5, client.classifyImages(in, Set.of(Category.SEXUAL)).size());
        assertEquals(3, stub.calls.get());
    }

    @Test
    void a4xxIsTheFileNotTheServiceAndDoesNotTripTheBreaker() {
        stub.forcedStatus = 422;
        for (int i = 0; i < 30; i++) {
            assertThrows(ImageUnscorableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
        }
        assertFalse(client.circuitOpen(), "a hostile client must not be able to open the breaker");
        stub.forcedStatus = 0;
        assertDoesNotThrow(() -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
    }

    @Test
    void a503CarriesRetryAfterAndIsNotRetriedInline() {
        stub.forcedStatus = 503;
        stub.forcedRetryAfter = "17";
        ShieldGemmaUnavailableException e = assertThrows(ShieldGemmaUnavailableException.class,
                () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
        assertEquals(17, e.retryAfterSeconds());
        assertEquals(1, stub.calls.get(), "503 backs off at the queue's pace, not in a tight loop");
        assertFalse(client.circuitOpen(), "overload is not a model failure");
    }

    @Test
    void aWrongApiKeyIsUnavailabilityNotUnscorable() {
        stub.expectedKey = "other-key";
        assertThrows(InferenceUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
    }

    @Test
    void serverErrorsAreRetriedThenReportedAsUnavailableAndOpenTheBreaker() {
        stub.forcedStatus = 500;
        for (int i = 0; i < 20 && !client.circuitOpen(); i++) {
            assertThrows(InferenceUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
        }
        assertTrue(client.circuitOpen());
        int before = stub.calls.get();
        assertThrows(ShieldGemmaUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
        assertEquals(before, stub.calls.get(), "an open breaker fails fast without calling the service");
    }

    @Test
    void aMissingCategoryInTheResponseIsMalformedNotZero() {
        stub.forcedBody = "{\"results\":[{\"scores\":{\"sexually_explicit\":0.1}}],\"model\":{\"name\":\"x\",\"revision\":\"r\"}}";
        stub.forcedStatus = 200;
        assertThrows(ShieldGemmaUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.values())));
    }

    @Test
    void outOfRangeOrWrongCountResponsesAreMalformed() {
        stub.forcedStatus = 200;
        stub.forcedBody = "{\"results\":[{\"scores\":{\"sexually_explicit\":1.7}}],\"model\":{}}";
        assertThrows(ShieldGemmaUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
        stub.forcedBody = "{\"results\":[],\"model\":{}}";
        assertThrows(ShieldGemmaUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
    }

    @Test
    void timeoutsAreUnavailability() {
        stub.delayMs = 2500;
        props.setImageTimeoutMs(300);
        props.setMaxAttempts(1);
        assertThrows(ShieldGemmaUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
    }

    @Test
    void connectionRefusedIsUnavailability() {
        props.setBaseUrl("http://127.0.0.1:1");
        assertThrows(InferenceUnavailableException.class, () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL)));
    }

    @Test
    void bulkheadLimitsConcurrentCallsAndRejectsTheOverflowAsRetryable() throws Exception {
        stub.delayMs = 600;
        props.setMaxInflight(1);
        props.setBulkheadWaitMs(100);
        client.init();   // rebuild the semaphore with the new limit
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            Callable<Object> call = () -> client.classifyImage(ImageInput.of(IMG_A, "a"), Set.of(Category.SEXUAL));
            Future<Object> f1 = ex.submit(call);
            Thread.sleep(80);
            Future<Object> f2 = ex.submit(call);
            int ok = 0, rejected = 0;
            for (Future<Object> f : List.of(f1, f2)) {
                try { f.get(); ok++; } catch (java.util.concurrent.ExecutionException e) {
                    assertInstanceOf(ShieldGemmaUnavailableException.class, e.getCause());
                    rejected++;
                }
            }
            assertEquals(1, ok);
            assertEquals(1, rejected);
            assertFalse(client.circuitOpen(), "a full bulkhead is not a model failure");
        } finally { ex.shutdownNow(); }
    }

    @Test
    void healthReportsReadinessAndIdentityWithoutTouchingCounters() {
        ShieldGemmaClient.Health h = client.health();
        assertTrue(h.up());
        assertTrue(h.modelReady());
        assertEquals("rev-test-1", h.identity().revision());
        assertEquals(0, client.stats().calls());
        props.setBaseUrl("http://127.0.0.1:1");
        assertFalse(client.health().up());
    }

    @Test
    void retryAfterParsingIsDefensive() {
        assertEquals(0, ShieldGemmaClient.parseRetryAfter(null));
        assertEquals(0, ShieldGemmaClient.parseRetryAfter("soon"));
        assertEquals(3600, ShieldGemmaClient.parseRetryAfter("999999"));
        assertEquals(12, ShieldGemmaClient.parseRetryAfter(" 12 "));
    }
}

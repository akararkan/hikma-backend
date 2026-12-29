package ak.dev.nibras.app.rabbitmq;

import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.image.ImageQueueConfig;
import ak.dev.nibras.app.media.video.VideoQueueConfig;
import ak.dev.nibras.app.moderation.safety.SafetyQueueConfig;
import ak.dev.nibras.app.moderation.safety.ShieldGemmaProperties;
import ak.dev.nibras.app.moderation.workflow.WorkflowQueueConfig;
import ak.dev.nibras.app.search.index.SearchQueueConfig;
import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import ak.dev.nibras.app.settings.data.erasure.AccountErasureOrchestrator;
import ak.dev.nibras.app.settings.data.erasure.AccountErasureQueueConfig;
import ak.dev.nibras.app.settings.data.erasure.AccountErasureStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.amqp.core.Queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The queue topologies of the image, video, moderation-workflow, safety (ShieldGemma) lane, search index and account-erasure
 * pipelines, exercised on the LOCAL RabbitMQ broker. Each topology is rebuilt from the real {@code Declarables} bean under
 * UNIQUE, test-only names ({@code it.<run>.<queue>}) bound to a private test exchange — the user's {@code irc.*} queues and
 * exchanges are never declared, bound or published to — and everything is deleted afterwards. Skipped when no broker answers.
 *
 * <p>Proves what the unit tests cannot: every work / retry / dead-letter routing key reaches the intended queue, a short
 * retry rung really dead-letters back into its work queue after its TTL, and the account-erasure consumer drives the
 * ladder through a real broker.</p>
 */
class LocalBrokerTopologyIT {

    static CachingConnectionFactory cf;
    static RabbitAdmin admin;
    static RabbitTemplate template;
    static final String RUN = "it." + UUID.randomUUID().toString().substring(0, 8) + ".";
    static final TopicExchange REAL = new TopicExchange("irc.topic.exchange");   // only used to READ names from the beans
    static TopicExchange testEx;
    static final List<String> declaredQueues = new ArrayList<>();

    @BeforeAll
    static void connect() {
        try {
            cf = new CachingConnectionFactory(System.getenv().getOrDefault("RABBITMQ_HOST", "localhost"),
                    Integer.parseInt(System.getenv().getOrDefault("RABBITMQ_PORT", "5672")));
            cf.setUsername(System.getenv().getOrDefault("RABBITMQ_USERNAME", "guest"));
            cf.setPassword(System.getenv().getOrDefault("RABBITMQ_PASSWORD", "guest"));
            cf.createConnection().close();
        } catch (Exception e) {
            if (cf != null) cf.destroy();
            cf = null;
            Assumptions.abort("no local RabbitMQ broker: " + e.getMessage());
            return;
        }
        admin = new RabbitAdmin(cf);
        template = new RabbitTemplate(cf);
        testEx = new TopicExchange(RUN + "exchange", false, true);
        admin.declareExchange(testEx);
    }

    @AfterAll
    static void cleanup() {
        if (admin == null) return;
        for (String q : declaredQueues) { try { admin.deleteQueue(q); } catch (Exception ignored) { } }
        try { admin.deleteExchange(testEx.getName()); } catch (Exception ignored) { }
        cf.destroy();
    }

    /** A rebuilt topology: original queue name → test queue name, plus the (rewritten) bindings. */
    record Topology(String pipeline, Map<String, String> names, List<Binding> bindings, Map<String, Map<String, Object>> args) { }

    static Topology rebuild(String pipeline, Declarables d) {
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Map<String, Object>> args = new LinkedHashMap<>();
        List<Binding> bindings = new ArrayList<>();
        for (Declarable x : d.getDeclarables()) {
            if (x instanceof Queue q) {
                String n = RUN + q.getName();
                Map<String, Object> a = new HashMap<>(q.getArguments());
                if (a.containsKey("x-dead-letter-exchange")) a.put("x-dead-letter-exchange", testEx.getName());   // never a real exchange
                // Durable (this broker refuses transient non-exclusive queues), with x-expires as a safety net: an unused test
                // queue removes itself after 10 minutes even if @AfterAll never runs.
                Map<String, Object> declared = new HashMap<>(a);
                declared.put("x-expires", 600_000);
                admin.declareQueue(new Queue(n, true, false, false, declared));
                declaredQueues.add(n);
                names.put(q.getName(), n);
                args.put(q.getName(), a);
            }
        }
        for (Declarable x : d.getDeclarables()) {
            if (x instanceof Binding b && b.getDestinationType() == Binding.DestinationType.QUEUE && names.containsKey(b.getDestination())) {
                Binding nb = new Binding(names.get(b.getDestination()), Binding.DestinationType.QUEUE, testEx.getName(), b.getRoutingKey(), null);
                admin.declareBinding(nb);
                bindings.add(nb);
            }
        }
        assertThat(names).as(pipeline + " declares queues").isNotEmpty();
        return new Topology(pipeline, names, bindings, args);
    }

    static String concrete(String routingKey) { return routingKey.replace("#", "probe").replace("*", "x"); }

    static Message probe(String text) {
        MessageProperties p = new MessageProperties();
        p.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        return new Message(text.getBytes(StandardCharsets.UTF_8), p);
    }

    /** Every binding's routing key delivers to its own queue (and a retry queue holds the message until its TTL). */
    static void assertRouting(Topology t) {
        for (Binding b : t.bindings()) {
            String key = concrete(b.getRoutingKey());
            String body = "{\"probe\":\"" + t.pipeline() + ":" + key + "\"}";
            template.send(testEx.getName(), key, probe(body));
            Message got = template.receive(b.getDestination(), 3000);
            assertThat(got).as(t.pipeline() + " key " + key + " → " + b.getDestination()).isNotNull();
            assertThat(new String(got.getBody(), StandardCharsets.UTF_8)).isEqualTo(body);
        }
    }

    static List<Topology> all() {
        return List.of(
                rebuild("image", new ImageQueueConfig().imageQueues(REAL, new ImageOptimizationProperties())),
                rebuild("video", new VideoQueueConfig().videoQueues(REAL)),
                rebuild("moderation-workflow", new WorkflowQueueConfig().moderationWorkflowQueues(REAL)),
                rebuild("safety-lane", new SafetyQueueConfig().safetyQueues(REAL, new ShieldGemmaProperties())),
                rebuild("search-index", new SearchQueueConfig().searchQueues(REAL)),
                rebuild("account-erasure", new AccountErasureQueueConfig().accountErasureQueues(REAL)));
    }

    @Test @DisplayName("every work / retry / dead-letter key of every pipeline reaches its queue on the real broker")
    void routing() {
        for (Topology t : all()) assertRouting(t);
    }

    @Test @DisplayName("a short retry rung dead-letters back into its work queue after the TTL (image and search ladders)")
    void retryRungsDeadLetterBack() throws Exception {
        for (Topology t : List.of(rebuild("image-ttl", new ImageQueueConfig().imageQueues(REAL, new ImageOptimizationProperties())),
                rebuild("search-ttl", new SearchQueueConfig().searchQueues(REAL)))) {
            Map.Entry<String, Map<String, Object>> rung = t.args().entrySet().stream()
                    .filter(e -> e.getValue().get("x-message-ttl") instanceof Number n && n.longValue() <= 6000)
                    .findFirst().orElseThrow(() -> new AssertionError(t.pipeline() + " has no short rung"));
            String backKey = (String) rung.getValue().get("x-dead-letter-routing-key");
            String rungQueue = t.names().get(rung.getKey());
            Binding rungBinding = t.bindings().stream().filter(b -> b.getDestination().equals(rungQueue)).findFirst().orElseThrow();
            Binding work = t.bindings().stream().filter(b -> concrete(b.getRoutingKey()).equals(backKey) || b.getRoutingKey().equals(backKey))
                    .findFirst().orElseThrow(() -> new AssertionError(t.pipeline() + ": no queue bound to " + backKey));
            template.send(testEx.getName(), concrete(rungBinding.getRoutingKey()), probe("{\"retry\":true}"));
            assertThat(template.receive(work.getDestination(), 500)).as("not before the TTL").isNull();
            Message back = template.receive(work.getDestination(), 12_000);
            assertThat(back).as(t.pipeline() + ": " + rung.getKey() + " dead-letters to " + backKey).isNotNull();
        }
    }

    @Test @DisplayName("the account-erasure consumer climbs its retry ladder, then dead-letters, through the real broker")
    void erasureConsumerThroughTheBroker() {
        Topology t = rebuild("erasure-e2e", new AccountErasureQueueConfig().accountErasureQueues(REAL));
        // A template that publishes for real, but to the TEST exchange instead of irc.topic.exchange.
        RabbitTemplate redirect = new RabbitTemplate(cf) {
            @Override public void send(String exchange, String routingKey, Message message) {
                super.send(testEx.getName(), routingKey, message);
            }
        };
        AccountErasureStore store = mock(AccountErasureStore.class);
        when(store.claim(any(), any(), anyString(), anyInt(), anyInt())).thenReturn(Optional.of(1));
        when(store.failed(any(), any(), anyString(), anyInt(), anyInt(), anyString())).thenReturn(AccountErasureStore.Status.RETRY);
        AccountErasure.Step broken = new AccountErasure.Step() {
            public String name() { return "it.broken"; }
            public AccountErasure.Phase phase() { return AccountErasure.Phase.ERASE; }
            public void run(UUID u) { throw new IllegalStateException("transient"); }
        };
        AccountErasureOrchestrator o = new AccountErasureOrchestrator(List.of(broken), store, redirect, new ObjectMapper(), new SimpleMeterRegistry());
        UUID user = UUID.randomUUID();

        o.request(user, Set.of(AccountErasure.Phase.ERASE), "it");
        Message first = template.receive(t.names().get(AccountErasureQueueConfig.QUEUE), 3000);
        assertThat(first).as("request() queued the work").isNotNull();

        o.onMessage(first);   // the step fails → rung 1
        Message onRung1 = template.receive(t.names().get("irc.queue.account.erasure.retry.1"), 3000);
        assertThat(onRung1).isNotNull();
        assertThat(new String(onRung1.getBody(), StandardCharsets.UTF_8)).contains("\"attempt\":1").contains(user.toString());

        String last = "{\"userId\":\"" + user + "\",\"phase\":\"ERASE\",\"attempt\":" + 4 + "}";
        o.onMessage(probe(last));   // past the last rung → DLQ
        Message dead = template.receive(t.names().get(AccountErasureQueueConfig.DLQ), 3000);
        assertThat(dead).as("dead-lettered").isNotNull();
    }

    @Test @DisplayName("the chat lanes (BF1/CH2) route too — checked only when their configuration classes construct")
    void chatLanesWhenPresent() {
        try {
            assertRouting(rebuild("chat-fanout", new ak.dev.nibras.app.chat.group.ChatFanoutQueueConfig().chatFanoutQueues(REAL)));
            assertRouting(rebuild("chat-attachments", new ak.dev.nibras.app.chat.attachments.ChatAttachmentLaneConfig()
                    .chatAttachmentQueues(REAL, new ChatExtrasProperties())));
        } catch (NoSuchMethodError | NoClassDefFoundError e) {
            Assumptions.abort("chat lane wiring changed: " + e.getMessage());
        }
    }
}

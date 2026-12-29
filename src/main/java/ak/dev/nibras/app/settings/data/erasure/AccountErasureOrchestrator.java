package ak.dev.nibras.app.settings.data.erasure;

import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Runs an account erasure as tracked, idempotent, queue-driven work (docs/privacy/ACCOUNT_ERASURE.md).
 *
 * <pre>
 *   deletion flow ──(AccountErasure.Requested, after commit)──► request(): one PENDING row per step ──► queue message
 *   consumer ──► process(): claim each unfinished step, run it, mark DONE / RETRY / FAILED
 *            └─ anything still RETRY → message to the TTL retry ladder; past the last rung → DLQ (+ rows stay visible)
 *   sweeper (every few minutes) ──► re-queues idle PENDING / RETRY rows and abandoned RUNNING claims;
 *                                   if the broker is unreachable it runs process() inline — erasure never waits on RabbitMQ
 * </pre>
 *
 * <p>A step failure never blocks the other steps. Nothing here throws into the deletion flow that triggered it.</p>
 */
@Slf4j
@Service
public class AccountErasureOrchestrator {

    public record Result(int done, int pending, int failed) {
        public boolean complete() { return pending == 0 && failed == 0; }
    }

    private final List<AccountErasure.Step> steps;
    private final AccountErasureStore store;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    @Value("${nibras.account-erasure.max-attempts:8}")
    int maxAttempts = 8;
    @Value("${nibras.account-erasure.stale-minutes:15}")
    int staleMinutes = 15;
    @Value("${nibras.account-erasure.idle-minutes:5}")
    int idleMinutes = 5;

    public AccountErasureOrchestrator(List<AccountErasure.Step> steps, AccountErasureStore store, RabbitTemplate rabbit,
                                      ObjectMapper mapper, MeterRegistry meters) {
        this.steps = steps == null ? List.of() : List.copyOf(steps);
        this.store = store; this.rabbit = rabbit; this.mapper = mapper; this.meters = meters;
        Set<String> names = new HashSet<>();
        for (AccountErasure.Step s : this.steps) {
            if (!names.add(s.phase() + ":" + s.name())) throw new IllegalStateException("duplicate erasure step " + s.name());
        }
    }

    public List<String> stepNames(AccountErasure.Phase phase) {
        return steps.stream().filter(s -> s.phase() == phase).map(AccountErasure.Step::name).sorted().toList();
    }

    // ── entry points ────────────────────────────────────────────────────────

    /** The deletion flows publish {@link AccountErasure.Requested}; work starts only once their transaction has committed. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRequested(AccountErasure.Requested e) {
        try {
            request(e.userId(), e.phases(), e.reason());
        } catch (RuntimeException ex) {
            // Must not surface in the deletion flow; the sweeper cannot see rows that were never written, so log loudly.
            log.error("[ERASURE] could not register erasure for user {} ({}): {}", e.userId(), e.phases(), ex.toString());
            meters.counter("account.erasure.request", "outcome", "error").increment();
        }
    }

    /** Registers (or re-registers) the steps of each phase and queues them. */
    public void request(UUID user, Set<AccountErasure.Phase> phases, String reason) {
        for (AccountErasure.Phase p : ordered(phases)) {
            store.request(user, p, stepNames(p), reason);
            meters.counter("account.erasure.request", "phase", p.name(), "outcome", "ok").increment();
            enqueueOrRun(user, p, 0);
        }
    }

    /** Runs every unfinished step of one phase for one user. Safe to call concurrently and repeatedly. */
    public Result process(UUID user, AccountErasure.Phase phase) {
        int done = 0, pending = 0, failed = 0;
        for (AccountErasure.Step step : steps) {
            if (step.phase() != phase) continue;
            store.ensure(user, phase, step.name());
            Optional<Integer> claim = store.claim(user, phase, step.name(), maxAttempts, staleMinutes);
            if (claim.isEmpty()) {
                AccountErasureStore.Status s = store.row(user, phase, step.name()).map(AccountErasureStore.Row::status)
                        .orElse(AccountErasureStore.Status.PENDING);
                if (s == AccountErasureStore.Status.DONE) done++;
                else if (s == AccountErasureStore.Status.FAILED) failed++;
                else pending++;                  // RUNNING elsewhere, or a row we could not claim right now
                continue;
            }
            int attempt = claim.get();
            long t0 = System.nanoTime();
            try {
                step.run(user);
                store.done(user, phase, step.name());
                done++;
                meters.counter("account.erasure.step", "step", step.name(), "outcome", "done").increment();
                log.info("[ERASURE] {} {} done for user {} (attempt {}, {} ms)", phase, step.name(), user, attempt,
                        (System.nanoTime() - t0) / 1_000_000);
            } catch (Exception ex) {
                AccountErasureStore.Status s = store.failed(user, phase, step.name(), attempt, maxAttempts,
                        ex.getClass().getSimpleName() + ": " + ex.getMessage());
                if (s == AccountErasureStore.Status.FAILED) failed++; else pending++;
                meters.counter("account.erasure.step", "step", step.name(), "outcome", s.name().toLowerCase(Locale.ROOT)).increment();
                log.warn("[ERASURE] {} {} failed for user {} (attempt {}/{}): {}", phase, step.name(), user, attempt, maxAttempts, ex.toString());
            }
        }
        return new Result(done, pending, failed);
    }

    // ── queue ───────────────────────────────────────────────────────────────

    @RabbitListener(queues = AccountErasureQueueConfig.QUEUE, concurrency = "1")
    public void onMessage(Message message) {
        UUID user;
        AccountErasure.Phase phase;
        int attempt;
        try {
            JsonNode n = mapper.readTree(message.getBody());
            user = UUID.fromString(n.path("userId").asText());
            phase = AccountErasure.Phase.valueOf(n.path("phase").asText());
            attempt = n.path("attempt").asInt(0);
        } catch (Exception bad) {
            log.warn("[ERASURE] dropping unreadable message: {}", bad.getMessage());
            meters.counter("account.erasure.message", "outcome", "dropped").increment();
            return;
        }
        Result r = process(user, phase);
        if (r.pending() > 0) {
            int next = attempt + 1;
            if (next > AccountErasureQueueConfig.RETRY_TTL_SECONDS.length) {
                send(AccountErasureQueueConfig.DEAD_KEY, user, phase, attempt);   // rows stay RETRY; the sweeper keeps trying
                meters.counter("account.erasure.message", "outcome", "dead").increment();
            } else {
                send(AccountErasureQueueConfig.RETRY_KEY_PREFIX + next, user, phase, next);
                meters.counter("account.erasure.message", "outcome", "retry").increment();
            }
        }
        if (r.failed() > 0) log.error("[ERASURE] {} for user {} has {} step(s) FAILED after {} attempts — see account_erasure_steps",
                phase, user, r.failed(), maxAttempts);
    }

    /** Re-queues idle and abandoned work; runs it inline when the broker cannot take it. */
    @Scheduled(initialDelayString = "${nibras.account-erasure.sweep-initial-ms:120000}", fixedDelayString = "${nibras.account-erasure.sweep-ms:300000}")
    public void sweep() {
        try {
            for (Map.Entry<UUID, AccountErasure.Phase> e : store.due(idleMinutes, staleMinutes, 200)) {
                enqueueOrRun(e.getKey(), e.getValue(), 0);
            }
        } catch (RuntimeException ex) {
            log.warn("[ERASURE] sweep failed: {}", ex.toString());
        }
    }

    private void enqueueOrRun(UUID user, AccountErasure.Phase phase, int attempt) {
        if (!send(AccountErasureQueueConfig.RUN_KEY, user, phase, attempt)) {
            log.warn("[ERASURE] broker unavailable — running {} for user {} inline", phase, user);
            try { process(user, phase); } catch (RuntimeException ex) { log.warn("[ERASURE] inline run failed: {}", ex.toString()); }
        }
    }

    boolean send(String key, UUID user, AccountErasure.Phase phase, int attempt) {
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            mp.setContentEncoding(StandardCharsets.UTF_8.name());
            byte[] body = mapper.writeValueAsBytes(Map.of("userId", user.toString(), "phase", phase.name(), "attempt", attempt));
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, key, new Message(body, mp));
            return true;
        } catch (Exception ex) {
            log.debug("[ERASURE] publish to {} failed: {}", key, ex.toString());
            return false;
        }
    }

    private static List<AccountErasure.Phase> ordered(Set<AccountErasure.Phase> phases) {
        List<AccountErasure.Phase> out = new ArrayList<>();
        if (phases.contains(AccountErasure.Phase.DEACTIVATE)) out.add(AccountErasure.Phase.DEACTIVATE);
        if (phases.contains(AccountErasure.Phase.ERASE)) out.add(AccountErasure.Phase.ERASE);
        return out;
    }
}

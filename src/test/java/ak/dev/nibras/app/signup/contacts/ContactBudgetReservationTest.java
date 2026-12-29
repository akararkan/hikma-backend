package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.signup.rules.ContactRules;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The daily upload budget is reserved atomically (INCRBY first), so parallel uploads cannot overspend it. */
class ContactBudgetReservationTest {

    final Map<String, Long> store = new HashMap<>();
    ContactService service;
    final boolean[] down = {false};

    @SuppressWarnings("unchecked")
    ContactService build() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(anyString(), anyLong())).thenAnswer(i -> {
            if (down[0]) throw new IllegalStateException("down");
            synchronized (store) { return store.merge(i.<String>getArgument(0), i.<Long>getArgument(1), Long::sum); }
        });
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        when(redis.delete(anyString())).thenAnswer(i -> { synchronized (store) { return store.remove(i.<String>getArgument(0)) != null; } });
        return new ContactService(null, redis, null, null, null, "pepper");
    }

    @Test
    void parallelUploadsNeverSpendMoreThanTheDailyCap() throws Exception {
        service = build();
        UUID me = new UUID(0, 7);
        AtomicLong granted = new AtomicLong();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        java.util.List<Future<?>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                long used = service.reserveUploaded(me, 500);
                long allowed = ContactRules.uploadBudget(new ContactRules.BudgetInput(100, used, 500, false)).allowed();
                service.releaseUploaded(me, 500 - allowed);
                granted.addAndGet(allowed);
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) f.get();
        pool.shutdown();
        assertEquals(ContactRules.BUDGET.PER_DAY, granted.get());
        assertEquals(ContactRules.BUDGET.PER_DAY, store.get("ct:up:" + me));
    }

    @Test
    void anUnreadableCounterMeansTheBudgetIsUsed() {
        service = build();
        down[0] = true;
        long used = service.reserveUploaded(new UUID(0, 8), 10);
        assertEquals(0, ContactRules.uploadBudget(new ContactRules.BudgetInput(100, used, 10, false)).allowed());
    }

    @Test
    void givingBackNeverLeavesANegativeBalance() {
        service = build();
        UUID me = new UUID(0, 9);
        service.releaseUploaded(me, 5);
        assertNull(store.get("ct:up:" + me));
    }
}

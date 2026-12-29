package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.security.otp.OtpProperties;
import ak.dev.nibras.app.signup.rules.SignupRules;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The OTP limits are reserved before they are compared, so parallel requests cannot all pass. Synthetic numbers only, in-memory store. */
class SignupOtpServiceTest {

    FakeRedis redis;
    SignupOtpService svc;
    final AtomicInteger sent = new AtomicInteger();

    @BeforeEach
    void setUp() {
        redis = new FakeRedis();
        OtpProperties otp = new OtpProperties();
        otp.setPepper("test-pepper");
        SignupCodeSender sender = (e164, code) -> { sent.incrementAndGet(); return true; };
        svc = new SignupOtpService(redis.template, otp, new SignupProperties(), sender, new SimpleMeterRegistry(), "test-pepper");
    }

    static String number(int i) { return "+9647700" + String.format("%06d", i); }

    /** Runs the tasks at the same moment and returns how many returned normally. */
    private int parallel(int n, java.util.function.IntFunction<Runnable> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Runnable r = task.apply(i);
            fs.add(pool.submit(() -> { go.await(); try { r.run(); return true; } catch (SignupOtpService.Refused e) { return false; } }));
        }
        go.countDown();
        int ok = 0;
        for (Future<Boolean> f : fs) if (f.get()) ok++;
        pool.shutdown();
        return ok;
    }

    @Test
    void parallelRequestsFromOneAddressStopAtTheIpLimit() throws Exception {
        int ok = parallel(80, i -> () -> svc.request(number(i), "IQ", "203.0.113.7", "dev" + i));
        assertEquals(SignupRules.OTP.PER_IP_PER_HOUR, ok);
        assertEquals(SignupRules.OTP.PER_IP_PER_HOUR, sent.get());
    }

    @Test
    void parallelRequestsForOneNumberSendOnlyOneCode() throws Exception {
        int ok = parallel(30, i -> () -> svc.request(number(1), "IQ", "198.51.100." + i, "dev" + i));
        assertEquals(1, ok);
        assertEquals(1, sent.get());
    }

    @Test
    void parallelRequestsFromOneDeviceStopAtTheDeviceLimit() throws Exception {
        int ok = parallel(40, i -> () -> svc.request(number(i), "IQ", "198.51.100." + i, "same-device"));
        assertEquals(SignupRules.OTP.PER_DEVICE_PER_DAY, ok);
    }

    @Test
    void resendTimerRefusesTooSoonAndReportsTheWait() {
        svc.request(number(2), "IQ", "198.51.100.1", "d1");
        SignupOtpService.Refused r = assertThrows(SignupOtpService.Refused.class, () -> svc.request(number(2), "IQ", "198.51.100.1", "d1"));
        assertEquals("too_soon", r.why());
        assertNotNull(r.retryAfterMs());
        assertTrue(r.retryAfterMs() > 0 && r.retryAfterMs() <= SignupRules.OTP.RESEND_DELAYS_MS.get(0));
        assertEquals(1, sent.get());
    }

    @Test
    void numberHourLimitHoldsAndARefusedRequestGivesItsReservationBack() {
        String n = number(3);
        String nh = svc.numberHmac(n);
        for (int i = 0; i < SignupRules.OTP.PER_NUMBER_PER_HOUR; i++) {
            svc.request(n, "IQ", "198.51.100.2", "dd" + i);
            redis.template.delete("su:rl:" + nh);              // skip the waiting time between sends
        }
        SignupOtpService.Refused r = assertThrows(SignupOtpService.Refused.class, () -> svc.request(n, "IQ", "198.51.100.2", "dd9"));
        assertEquals("number_hour", r.why());
        assertEquals(SignupRules.OTP.PER_NUMBER_PER_HOUR, redis.value("su:nh:" + nh));
        assertEquals(SignupRules.OTP.PER_NUMBER_PER_HOUR, sent.get());
        assertNull(redis.data.get("su:rl:" + nh), "a refused request must not leave its own timer behind");
    }

    @Test
    void anUnsupportedCountryCountsNothing() {
        assertThrows(SignupOtpService.Refused.class, () -> svc.request("+4412345678", "ZZ", "198.51.100.3", "d"));
        assertTrue(redis.data.keySet().stream().noneMatch(k -> k.startsWith("su:nh:") || k.startsWith("su:ins:") || k.startsWith("su:rl:")));
    }

    @Test
    void failsClosedWhenTheStoreIsDown() {
        redis.down = true;
        SignupOtpService.Refused r = assertThrows(SignupOtpService.Refused.class, () -> svc.request(number(4), "IQ", "198.51.100.4", "d"));
        assertEquals("unavailable", r.why());
        assertEquals(0, sent.get());
        assertNotNull(svc.usernameCheckRetryAfterMs("00000000-0000-0000-0000-000000000001"));
    }

    @Test
    void usernameChecksAreLimitedPerSessionEvenInParallel() throws Exception {
        String sid = "00000000-0000-0000-0000-0000000000aa";
        int ok = parallel(100, i -> () -> { if (svc.usernameCheckRetryAfterMs(sid) != null) throw new SignupOtpService.Refused("x", null); });
        assertEquals(SignupOtpService.USERNAME_CHECKS_PER_MINUTE, ok);
        assertNotNull(svc.usernameCheckRetryAfterMs(sid));
        assertNull(svc.usernameCheckRetryAfterMs("00000000-0000-0000-0000-0000000000bb"), "another session has its own budget");
        assertTrue(redis.data.keySet().stream().noneMatch(k -> k.contains(sid)), "the session id is never stored in the clear");
    }
}

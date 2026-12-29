package ak.dev.nibras.app.create.job;

import java.util.function.DoubleSupplier;

/** Exponential backoff with jitter and a cap (spec §5.6 "retry with exponential backoff and jitter, a maximum attempt count"). */
public final class Backoff {

    private Backoff() { }

    /**
     * @param attempt 1 for the first failure
     * @param random  a source of [0,1) (injected so tests are deterministic)
     * @return seconds to wait, in {@code [0.75x, 1.25x]} of the exponential value, never more than {@code maxSeconds}
     */
    public static long delaySeconds(int attempt, int baseSeconds, int maxSeconds, DoubleSupplier random) {
        int a = Math.max(1, attempt);
        double exp = baseSeconds * Math.pow(2, Math.min(a - 1, 20));
        double capped = Math.min(exp, maxSeconds);
        double jitter = 0.75 + 0.5 * random.getAsDouble();
        return Math.min((long) maxSeconds, Math.max(1L, Math.round(capped * jitter)));
    }
}

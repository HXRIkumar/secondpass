package dev.secondpass.experiments;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

/**
 * Stands in for the model during load tests. It makes no network calls and costs nothing; it
 * only behaves like a paid, rate-limited API: each call takes a while, a provider-side limit of
 * {@code rpm} calls per rolling minute answers "too many requests" past that, a share of calls
 * fail, and once {@code spendCap} would be passed it refuses every further call.
 */
final class ModelStub {
    record Settings(Duration minLatency, Duration maxLatency, int rpm, BigDecimal costPerCall,
                    BigDecimal spendCap, double errorShare, long seed) {}

    sealed interface Reply permits Ok, Throttled, Failed, CapReached {}

    record Ok(BigDecimal cost) implements Reply {}

    record Throttled(long retryAfterMs) implements Reply {}

    record Failed(String error) implements Reply {}

    record CapReached(BigDecimal spent) implements Reply {}

    private final Settings settings;
    private final Random random;
    private final Deque<Long> window = new ArrayDeque<>();
    private BigDecimal spent = BigDecimal.ZERO, reserved = BigDecimal.ZERO;
    private long calls, throttled, failed, refused;

    ModelStub(Settings settings) {
        this.settings = settings;
        this.random = new Random(settings.seed());
    }

    Reply call() throws InterruptedException {
        long latency;
        boolean fail;
        synchronized (this) {
            long now = System.nanoTime();
            while (!window.isEmpty() && now - window.peekFirst() >= 60_000_000_000L) window.pollFirst();
            if (spent.add(reserved).add(settings.costPerCall()).compareTo(settings.spendCap()) > 0) {
                refused++;
                return new CapReached(spent);
            }
            if (window.size() >= settings.rpm()) {
                throttled++;
                return new Throttled(Math.max(1, (window.peekFirst() + 60_000_000_000L - now) / 1_000_000));
            }
            window.addLast(now);
            reserved = reserved.add(settings.costPerCall());
            calls++;
            long min = settings.minLatency().toMillis(), max = settings.maxLatency().toMillis();
            latency = min + (max > min ? random.nextLong(max - min + 1) : 0);
            fail = random.nextDouble() < settings.errorShare();
        }
        Thread.sleep(latency);
        synchronized (this) {
            reserved = reserved.subtract(settings.costPerCall());
            if (fail) {
                failed++;
                return new Failed("model call failed (simulated)");
            }
            spent = spent.add(settings.costPerCall());
            return new Ok(settings.costPerCall());
        }
    }

    synchronized BigDecimal spent() {
        return spent;
    }

    synchronized long calls() {
        return calls;
    }

    synchronized long throttled() {
        return throttled;
    }

    synchronized long failed() {
        return failed;
    }

    synchronized long refused() {
        return refused;
    }
}

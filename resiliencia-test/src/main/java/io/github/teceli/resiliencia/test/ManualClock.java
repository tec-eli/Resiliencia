package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Deterministic {@link Clock} for tests: time only moves when advanced explicitly via
 * {@link #advance} or when a pattern sleeps, so timing-based behavior (Retry backoff,
 * RateLimiter windows) can be asserted exactly and runs instantly.
 *
 * <p>Thread-safe: patterns may read and sleep on this clock from multiple threads.
 */
public final class ManualClock implements Clock {

    private static final Instant DEFAULT_START = Instant.parse("2020-01-01T00:00:00Z");

    // A lock rather than synchronized, which would pin virtual threads.
    private final ReentrantLock lock = new ReentrantLock();
    private Instant now;
    private long nanos;

    private ManualClock(Instant start) {
        this.now = start;
    }

    /**
     * A manual clock starting at a fixed, arbitrary instant.
     */
    public static ManualClock create() {
        return new ManualClock(DEFAULT_START);
    }

    /**
     * A manual clock starting at the given instant.
     */
    public static ManualClock startingAt(Instant start) {
        Objects.requireNonNull(start, "start must not be null");
        return new ManualClock(start);
    }

    @Override
    public Instant instant() {
        lock.lock();
        try {
            return now;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long nanoTime() {
        lock.lock();
        try {
            return nanos;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Does not block: advances the clock by the requested duration and returns immediately. Like
     * {@link Clock#systemClock()}, rejects a negative duration and throws if the calling thread is
     * interrupted, clearing its interrupt status.
     */
    @Override
    public void sleep(Duration duration) throws InterruptedException {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        if (Thread.interrupted()) {
            throw new InterruptedException("interrupted before sleeping");
        }
        advance(duration);
    }

    /**
     * Move the clock forward by the given duration. A duration too long to represent moves it to the
     * furthest time it can hold.
     */
    public void advance(Duration duration) {
        Objects.requireNonNull(duration, "duration must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        lock.lock();
        try {
            now = saturatedPlus(now, duration);
            nanos = saturatedPlus(nanos, duration);
        } finally {
            lock.unlock();
        }
    }

    private static Instant saturatedPlus(Instant instant, Duration duration) {
        try {
            return instant.plus(duration);
        } catch (ArithmeticException | DateTimeException e) {
            return Instant.MAX;
        }
    }

    private static long saturatedPlus(long nanos, Duration duration) {
        try {
            return Math.addExact(nanos, duration.toNanos());
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }
}

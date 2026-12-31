package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.time.Duration;
import java.util.Objects;

/**
 * The options of a Bulkhead. Immutable: each {@code withX} method returns a new configuration and
 * leaves this one unchanged, so one configuration can be shared and refined freely.
 */
public final class BulkheadConfig {

    private final int maxConcurrentCalls;
    private final Duration maxWait;
    private final Clock clock;

    private BulkheadConfig(int maxConcurrentCalls, Duration maxWait, Clock clock) {
        if (maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("maxConcurrentCalls must be >= 1");
        }
        Objects.requireNonNull(maxWait, "maxWait must not be null");
        if (maxWait.isNegative()) {
            throw new IllegalArgumentException("maxWait must be >= 0");
        }
        this.maxConcurrentCalls = maxConcurrentCalls;
        this.maxWait = maxWait;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * A configuration that allows the given number of concurrent calls and rejects the excess
     * ones immediately.
     *
     * @param maxConcurrentCalls maximum number of calls running at the same time, at least 1
     */
    public static BulkheadConfig of(int maxConcurrentCalls) {
        return new BulkheadConfig(maxConcurrentCalls, Duration.ZERO, Clock.systemClock());
    }

    /**
     * Maximum number of calls running at the same time. Must be at least 1.
     */
    public BulkheadConfig withMaxConcurrentCalls(int maxConcurrentCalls) {
        return new BulkheadConfig(maxConcurrentCalls, maxWait, clock);
    }

    /**
     * How long an excess call may wait for a permit before being rejected. Must not be negative.
     * Default: zero, which rejects immediately.
     */
    public BulkheadConfig withMaxWait(Duration maxWait) {
        return new BulkheadConfig(maxConcurrentCalls, maxWait, clock);
    }

    /**
     * Source of the event timestamps. The wait for a permit always uses real time. Default: the
     * system clock.
     */
    public BulkheadConfig withClock(Clock clock) {
        return new BulkheadConfig(maxConcurrentCalls, maxWait, clock);
    }

    /**
     * Maximum number of calls running at the same time.
     */
    public int maxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    /**
     * How long an excess call may wait for a permit before being rejected.
     */
    public Duration maxWait() {
        return maxWait;
    }

    /**
     * Source of the event timestamps.
     */
    public Clock clock() {
        return clock;
    }
}

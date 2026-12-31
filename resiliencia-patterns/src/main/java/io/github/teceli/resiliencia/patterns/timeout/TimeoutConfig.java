package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.time.Duration;
import java.util.Objects;

/**
 * The options of a Timeout. Immutable: each {@code withX} method returns a new configuration and
 * leaves this one unchanged, so one configuration can be shared and refined freely.
 */
public final class TimeoutConfig {

    private final Duration timeout;
    private final boolean cancelOnTimeout;
    private final Clock clock;

    private TimeoutConfig(Duration timeout, boolean cancelOnTimeout, Clock clock) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.timeout = timeout;
        this.cancelOnTimeout = cancelOnTimeout;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * A configuration with the given limit, which interrupts the operation when it passes. There is
     * no default limit, because it depends on what the operation does.
     *
     * @param timeout how long the operation may take, greater than zero
     */
    public static TimeoutConfig of(Duration timeout) {
        return new TimeoutConfig(timeout, true, Clock.systemClock());
    }

    /**
     * How long the operation may take before the caller stops waiting. Must be greater than zero.
     */
    public TimeoutConfig withTimeout(Duration timeout) {
        return new TimeoutConfig(timeout, cancelOnTimeout, clock);
    }

    /**
     * Whether the thread of the operation is interrupted when the limit passes. Set it to false to
     * let the operation finish on its own, for example because it holds resources that must be
     * released cleanly. The caller stops waiting at once in both cases, and an operation that has not
     * started yet, because it waits for a bulkhead permit or for a retry, no longer starts. Default:
     * true.
     */
    public TimeoutConfig withCancelOnTimeout(boolean cancelOnTimeout) {
        return new TimeoutConfig(timeout, cancelOnTimeout, clock);
    }

    /**
     * Source of the event timestamps and elapsed times. The limit itself always uses real time.
     * Default: the system clock.
     */
    public TimeoutConfig withClock(Clock clock) {
        return new TimeoutConfig(timeout, cancelOnTimeout, clock);
    }

    /**
     * How long the operation may take before the caller stops waiting.
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Whether the thread of the operation is interrupted when the limit passes.
     */
    public boolean cancelOnTimeout() {
        return cancelOnTimeout;
    }

    /**
     * Source of the event timestamps and elapsed times.
     */
    public Clock clock() {
        return clock;
    }
}

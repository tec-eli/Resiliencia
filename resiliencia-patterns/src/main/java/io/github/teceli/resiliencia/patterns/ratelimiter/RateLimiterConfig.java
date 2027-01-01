package io.github.teceli.resiliencia.patterns.ratelimiter;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.time.Duration;
import java.util.Objects;

/**
 * The options of a RateLimiter. Immutable: each {@code withX} method returns a new configuration and
 * leaves this one unchanged, so one configuration can be shared and refined freely.
 */
public final class RateLimiterConfig {

    private final int limit;
    private final Duration period;
    private final Duration maxWait;
    private final Clock clock;

    private RateLimiterConfig(int limit, Duration period, Duration maxWait, Clock clock) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        Objects.requireNonNull(period, "period must not be null");
        if (period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("period must be positive");
        }
        Objects.requireNonNull(maxWait, "maxWait must not be null");
        if (maxWait.isNegative()) {
            throw new IllegalArgumentException("maxWait must be >= 0");
        }
        this.limit = limit;
        this.period = period;
        this.maxWait = maxWait;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * A configuration that allows {@code limit} calls per {@code period} and rejects the excess ones
     * immediately.
     *
     * @param limit  maximum number of calls per period, at least 1
     * @param period length of each period, greater than zero
     */
    public static RateLimiterConfig of(int limit, Duration period) {
        return new RateLimiterConfig(limit, period, Duration.ZERO, Clock.systemClock());
    }

    /**
     * Maximum number of calls per period. Must be at least 1.
     */
    public RateLimiterConfig withLimit(int limit) {
        return new RateLimiterConfig(limit, period, maxWait, clock);
    }

    /**
     * Length of each period. Must be greater than zero.
     */
    public RateLimiterConfig withPeriod(Duration period) {
        return new RateLimiterConfig(limit, period, maxWait, clock);
    }

    /**
     * How long an excess call may wait for the next period before being rejected. Must not be
     * negative. Default: zero, which rejects immediately.
     */
    public RateLimiterConfig withMaxWait(Duration maxWait) {
        return new RateLimiterConfig(limit, period, maxWait, clock);
    }

    /**
     * Source of time for the periods, the waits and the event timestamps. A manual clock makes tests
     * instant and exact. Default: the system clock.
     */
    public RateLimiterConfig withClock(Clock clock) {
        return new RateLimiterConfig(limit, period, maxWait, clock);
    }

    /**
     * Maximum number of calls per period.
     */
    public int limit() {
        return limit;
    }

    /**
     * Length of each period.
     */
    public Duration period() {
        return period;
    }

    /**
     * How long an excess call may wait for the next period before being rejected.
     */
    public Duration maxWait() {
        return maxWait;
    }

    /**
     * Source of time for the periods, the waits and the event timestamps.
     */
    public Clock clock() {
        return clock;
    }
}

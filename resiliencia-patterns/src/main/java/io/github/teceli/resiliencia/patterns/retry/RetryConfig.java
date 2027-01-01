package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The options of a Retry. Immutable: each {@code withX} method returns a new configuration and
 * leaves this one unchanged, so one configuration can be shared and refined freely.
 */
public final class RetryConfig {

    private static final RetryConfig DEFAULTS = new RetryConfig(3, Duration.ofMillis(100), 2.0, null, 0.0, null,
            RetryConfig::isIoFailure, Clock.systemClock());

    private final int maxAttempts;
    private final Duration initialDelay;
    private final double backoffMultiplier;
    private final Duration maxDelay; // null means no limit
    private final double jitterFactor;
    private final Duration overallDeadline; // null means no deadline
    private final Predicate<Throwable> shouldRetry;
    private final Clock clock;

    private RetryConfig(int maxAttempts, Duration initialDelay, double backoffMultiplier, Duration maxDelay,
                        double jitterFactor, Duration overallDeadline, Predicate<Throwable> shouldRetry,
                        Clock clock) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (!(backoffMultiplier >= 1.0)) {
            throw new IllegalArgumentException("backoffMultiplier must be >= 1.0");
        }
        if (!(jitterFactor >= 0.0 && jitterFactor <= 1.0)) {
            throw new IllegalArgumentException("jitterFactor must be between 0.0 and 1.0");
        }
        this.maxAttempts = maxAttempts;
        this.initialDelay = initialDelay;
        this.backoffMultiplier = backoffMultiplier;
        this.maxDelay = maxDelay;
        this.jitterFactor = jitterFactor;
        this.overallDeadline = overallDeadline;
        this.shouldRetry = Objects.requireNonNull(shouldRetry, "shouldRetry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    private static boolean isIoFailure(Throwable failure) {
        return failure instanceof IOException || failure instanceof UncheckedIOException;
    }

    /**
     * 3 attempts, waiting 100 ms and then 200 ms between them, and only for I/O failures.
     */
    public static RetryConfig defaults() {
        return DEFAULTS;
    }

    /**
     * Maximum number of attempts, including the first one, so 1 disables retrying. Must be at least
     * 1. Default: 3.
     */
    public RetryConfig withMaxAttempts(int maxAttempts) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                overallDeadline, shouldRetry, clock);
    }

    /**
     * Wait before the first retry. Later waits grow from it, as set with
     * {@link #withBackoffMultiplier}. Must not be negative. Default: 100 ms.
     */
    public RetryConfig withInitialDelay(Duration initialDelay) {
        return new RetryConfig(maxAttempts, requireNonNegative(initialDelay, "initialDelay"), backoffMultiplier,
                maxDelay, jitterFactor, overallDeadline, shouldRetry, clock);
    }

    /**
     * Factor applied to the delay after each failed attempt. Must be at least 1.0, which keeps the
     * delay constant. Default: 2.0.
     */
    public RetryConfig withBackoffMultiplier(double backoffMultiplier) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                overallDeadline, shouldRetry, clock);
    }

    /**
     * Hard limit for every wait, including the first one and the effect of jitter. A longer delay is
     * shortened to it, not rejected. Must not be negative. Default: no limit.
     */
    public RetryConfig withMaxDelay(Duration maxDelay) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier,
                requireNonNegative(maxDelay, "maxDelay"), jitterFactor, overallDeadline, shouldRetry, clock);
    }

    /**
     * Draw each wait at random between {@code delay * (1 - factor)} and {@code delay * (1 + factor)},
     * so that clients that failed together do not retry together. The range never goes above
     * {@link #withMaxDelay}: a delay already at that limit is drawn between {@code delay * (1 - factor)} and
     * the limit. Must be between 0.0, which disables it, and 1.0. Default: 0.0.
     */
    public RetryConfig withJitter(double jitterFactor) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                overallDeadline, shouldRetry, clock);
    }

    /**
     * Limit for the total time spent on attempts and waits, measured from the first attempt. It is
     * checked between attempts and never interrupts one in progress. Reaching it counts as running
     * out of attempts. Must not be negative. Default: no limit.
     */
    public RetryConfig withOverallDeadline(Duration overallDeadline) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                requireNonNegative(overallDeadline, "overallDeadline"), shouldRetry, clock);
    }

    /**
     * Decides whether a failure is worth retrying. It is asked once per failed attempt, also after
     * the last one. If the predicate throws, that is logged and the failure is not retried. A cancelled
     * call is never retried, whatever the predicate says.
     *
     * <p>It replaces the default, so include I/O failures if they should still be retried. Default:
     * {@code IOException}, {@code UncheckedIOException} and their subclasses. Causes are not
     * inspected, and the rejections and timeouts of other patterns are not retried.
     */
    public RetryConfig withShouldRetry(Predicate<Throwable> shouldRetry) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                overallDeadline, shouldRetry, clock);
    }

    /**
     * Source of time for the waits, the overall deadline and the event timestamps. A manual clock
     * makes tests instant and exact. Default: the system clock.
     */
    public RetryConfig withClock(Clock clock) {
        return new RetryConfig(maxAttempts, initialDelay, backoffMultiplier, maxDelay, jitterFactor,
                overallDeadline, shouldRetry, clock);
    }

    private static Duration requireNonNegative(Duration duration, String option) {
        Objects.requireNonNull(duration, () -> option + " must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException(option + " must be >= 0");
        }
        return duration;
    }

    /**
     * Maximum number of attempts, including the first one.
     */
    public int maxAttempts() {
        return maxAttempts;
    }

    /**
     * Wait before the first retry.
     */
    public Duration initialDelay() {
        return initialDelay;
    }

    /**
     * Factor applied to the delay after each failed attempt.
     */
    public double backoffMultiplier() {
        return backoffMultiplier;
    }

    /**
     * Hard limit for every wait, or empty if there is none.
     */
    public Optional<Duration> maxDelay() {
        return Optional.ofNullable(maxDelay);
    }

    /**
     * Random spread of each wait, as a fraction of the delay.
     */
    public double jitterFactor() {
        return jitterFactor;
    }

    /**
     * Limit for the total time spent on attempts and waits, or empty if there is none.
     */
    public Optional<Duration> overallDeadline() {
        return Optional.ofNullable(overallDeadline);
    }

    /**
     * Decides whether a failure is worth retrying.
     */
    public Predicate<Throwable> shouldRetry() {
        return shouldRetry;
    }

    /**
     * Source of time for the waits, the overall deadline and the event timestamps.
     */
    public Clock clock() {
        return clock;
    }
}

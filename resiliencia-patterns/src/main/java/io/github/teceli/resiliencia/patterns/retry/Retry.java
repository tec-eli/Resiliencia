package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import io.github.teceli.resiliencia.patterns.internal.Failures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry pattern: run an operation again when it fails, up to a maximum number of attempts, with
 * exponential backoff, an optional limit for each wait, jitter and a filter for the failures worth
 * retrying.
 *
 * <p>If it gives up, the caller gets the exception of the last attempt unchanged, so adding a Retry
 * never breaks an existing {@code catch} block. Only its events tell how many attempts were made
 * and why it stopped.
 *
 * <p>A rejection means that the operation never ran. So if the last attempt was rejected by an inner
 * pattern but an earlier one did run, the caller gets the failure of the last attempt that ran.
 *
 * <p>Thread-safe: create it once and share it.
 */
public final class Retry extends Resilient {

    private static final Logger log = LoggerFactory.getLogger(Retry.class);

    private final String name;
    private final RetryConfig config;
    private final long maxDelayNanos;
    private final EventEmitter<RetryEvent> events = new EventEmitter<>(log);
    private final Clock clock;

    private Retry(String name, RetryConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.maxDelayNanos = config.maxDelay().map(Retry::saturatedNanos).orElse(Long.MAX_VALUE);
        this.clock = config.clock();
    }

    /**
     * A Retry with the default configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one derived from a
     *             request or a tenant, because it is used as a metric tag.
     */
    public static Retry of(String name) {
        return new Retry(name, RetryConfig.defaults());
    }

    /**
     * A Retry with the given configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one derived from a
     *             request or a tenant, because it is used as a metric tag.
     */
    public static Retry of(String name, RetryConfig config) {
        return new Retry(name, config);
    }

    /**
     * The name identifying this instance, used in events.
     */
    public String name() {
        return name;
    }

    /**
     * The options this instance was created with.
     */
    public RetryConfig config() {
        return config;
    }

    /**
     * The events of this instance.
     */
    public EventStream<RetryEvent> events() {
        return events;
    }

    @Override
    public String patternName() {
        return "retry";
    }

    @Override
    public PatternKind patternKind() {
        return PatternKind.RETRY;
    }

    /**
     * Whether an overall deadline is configured.
     */
    @Override
    public boolean hasOwnDeadline() {
        return config.overallDeadline().isPresent();
    }

    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        Failures.throwIfInterrupted();
        var startNanos = clock.nanoTime();
        var delayNanos = Math.min(saturatedNanos(config.initialDelay()), maxDelayNanos);
        Exception reported = null;

        for (int attempt = 1; ; attempt++) {
            T result = null;
            Exception failure = null;
            try {
                result = operation.execute();
            } catch (Exception e) {
                failure = e;
            } catch (Throwable e) {
                // Never retried, but reported like any other failure that is not, so the call is not missing
                // from the metrics.
                events.emit(new RetryEvent.AttemptFailed(clock.instant(), name, attempt, e));
                events.emit(new RetryEvent.NotRetryable(clock.instant(), name, attempt, e));
                throw e;
            }
            if (failure == null) {
                events.emit(new RetryEvent.Succeeded(clock.instant(), name, attempt));
                return result;
            }
            reported = failureToReport(reported, failure);
            if (!waitToRetry(failure, reported, attempt, startNanos, delayNanos)) {
                throw Failures.<X>asDeclared(reported);
            }
            delayNanos = Math.min((long) (delayNanos * config.backoffMultiplier()), maxDelayNanos);
        }
    }

    /**
     * What the caller gets if no more attempts follow: the latest failure, except that a rejection
     * never hides an earlier attempt that ran.
     */
    private static Exception failureToReport(Exception earlier, Exception latest) {
        var earlierRan = earlier != null && !(earlier instanceof RejectedException);
        return earlierRan && latest instanceof RejectedException ? earlier : latest;
    }

    /**
     * Reacts to a failed attempt: either waits and returns true, so that another attempt follows, or
     * reports why the loop stops and returns false.
     *
     * @param failure  what the attempt threw
     * @param reported what the caller gets if the loop stops here
     */
    private boolean waitToRetry(Exception failure, Exception reported, int attempt, long startNanos,
                                long delayNanos) {
        var interrupted = Failures.isInterruption(failure);
        events.emit(new RetryEvent.AttemptFailed(clock.instant(), name, attempt, failure));
        // An enclosing deadline that expired also interrupts the thread, but nobody cancelled the call.
        if (interrupted && !DeadlineScope.isExpired()) {
            events.emit(new RetryEvent.Interrupted(clock.instant(), name, attempt, failure));
            throw Failures.cancelled(failure);
        }
        // Asked before counting attempts, so a failure that is not worth retrying is reported as
        // such also on the last attempt.
        if (!isWorthRetrying(failure)) {
            events.emit(new RetryEvent.NotRetryable(clock.instant(), name, attempt, failure));
            return false;
        }
        var waitNanos = applyJitter(delayNanos);
        if (attempt == config.maxAttempts() || deadlineReachedWithin(waitNanos, startNanos)) {
            return exhausted(attempt, failure);
        }
        DeadlineScope.continueAfterRejection();
        try {
            clock.sleep(Duration.ofNanos(waitNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (DeadlineScope.isExpired()) {
                return exhausted(attempt, failure);
            }
            events.emit(new RetryEvent.Interrupted(clock.instant(), name, attempt, failure));
            throw new CancelledException("Interrupted while waiting to retry", reported);
        }
        // The wait can take longer than asked for, and no attempt may start after a deadline.
        if (deadlineReachedWithin(0, startNanos)) {
            return exhausted(attempt, failure);
        }
        return true;
    }

    private boolean exhausted(int attempt, Exception failure) {
        events.emit(new RetryEvent.Exhausted(clock.instant(), name, attempt, failure));
        return false;
    }

    /**
     * Whether the overall deadline or an enclosing one leaves no time for another attempt after the
     * given wait.
     */
    private boolean deadlineReachedWithin(long waitNanos, long startNanos) {
        if (DeadlineScope.isExpired()) {
            return true;
        }
        var elapsedNanos = clock.nanoTime() - startNanos;
        return config.overallDeadline()
                .filter(deadline -> waitNanos >= saturatedNanos(deadline) - elapsedNanos)
                .isPresent();
    }

    /**
     * Shifts the delay by a uniformly random offset of up to {@code delay * jitter} in each
     * direction, but never above the maximum delay. The range itself is cut there, and not the result:
     * otherwise half of the waits would be exactly the maximum once the delay reaches it, and clients
     * that failed together would retry together.
     */
    private long applyJitter(long delayNanos) {
        // A double cannot hold every long, so the product can end up slightly above a very long delay.
        var below = Math.min((long) (delayNanos * config.jitter()), delayNanos);
        if (below <= 0) {
            return delayNanos;
        }
        var above = Math.min(below, maxDelayNanos - delayNanos);
        return delayNanos + ThreadLocalRandom.current().nextLong(-below, above + 1);
    }

    /** The duration in nanoseconds, capped at {@code Long.MAX_VALUE} (about 292 years). */
    private static long saturatedNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /** A predicate that throws must not replace the failure of the operation. */
    private boolean isWorthRetrying(Exception failure) {
        try {
            return config.shouldRetry().test(failure);
        } catch (Exception e) {
            log.warn("shouldRetry threw while testing {}", failure.getClass().getSimpleName(), e);
            return false;
        }
    }
}

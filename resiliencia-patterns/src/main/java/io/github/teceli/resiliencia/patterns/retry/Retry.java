package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * Retry pattern: execute an operation, retrying on failure up to maxAttempts.
 * Supports exponential backoff with an optional max-delay cap and jitter, and
 * conditional retry (filter which exceptions to retry).
 *
 * Immutable and reusable: each {@code withX} method returns a new, independently
 * usable {@code Retry} instance rather than mutating this one.
 */
public final class Retry implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(Retry.class);
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_INITIAL_DELAY_NANOS = 100_000_000L;
    private static final double DEFAULT_BACKOFF_MULTIPLIER = 2.0;
    private static final long DEFAULT_MAX_DELAY_NANOS = Long.MAX_VALUE;
    private static final double DEFAULT_JITTER_FACTOR = 0.0;
    private static final long NO_DEADLINE = -1;

    private final String name;
    private final int maxAttempts;
    private final long initialDelayNanos;
    private final double backoffMultiplier;
    private final long maxDelayNanos;
    private final double jitterFactor;
    private final long overallDeadlineNanos;
    private final Predicate<Throwable> shouldRetry;
    private final List<ResilienceEvent.Listener> listeners;
    private final Clock clock;

    private Retry(String name, int maxAttempts, long initialDelayNanos, double backoffMultiplier,
                  long maxDelayNanos, double jitterFactor, long overallDeadlineNanos,
                  Predicate<Throwable> shouldRetry, List<ResilienceEvent.Listener> listeners, Clock clock) {
        Objects.requireNonNull(name, "name must not be null");
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
        if (!(backoffMultiplier >= 1.0)) throw new IllegalArgumentException("backoffMultiplier must be >= 1.0");
        if (!(jitterFactor >= 0.0 && jitterFactor <= 1.0)) {
            throw new IllegalArgumentException("jitterFactor must be between 0.0 and 1.0");
        }
        Objects.requireNonNull(shouldRetry, "shouldRetry must not be null");
        Objects.requireNonNull(clock, "clock must not be null");
        this.name = name;
        this.maxAttempts = maxAttempts;
        this.initialDelayNanos = initialDelayNanos;
        this.backoffMultiplier = backoffMultiplier;
        this.maxDelayNanos = maxDelayNanos;
        this.jitterFactor = jitterFactor;
        this.overallDeadlineNanos = overallDeadlineNanos;
        this.shouldRetry = shouldRetry;
        this.listeners = List.copyOf(listeners);
        this.clock = clock;
    }

    /**
     * A {@code Retry} instance configured with sensible defaults, ready to use as-is
     * or refine further via {@code withX} methods.
     *
     * By default, retries only on {@code IOException} and {@code UncheckedIOException} (and their
     * subclasses), which are assumed to be transient (network errors, timeouts, connection resets).
     * {@code UncheckedIOException} is included because an operation cannot throw a checked
     * {@code IOException}, so an I/O failure reaches Retry wrapped in it. The cause chain is not
     * inspected. Other exceptions are treated as permanent failures. To customize, use
     * {@link #withShouldRetry(Predicate)}, which replaces this default entirely.
     *
     * @param name identifier used in every {@link RetryEvent} emitted by this instance. Not
     *             enforced unique across instances — there is no global registry to check against.
     */
    public static Retry create(String name) {
        return new Retry(name, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_DELAY_NANOS, DEFAULT_BACKOFF_MULTIPLIER,
                DEFAULT_MAX_DELAY_NANOS, DEFAULT_JITTER_FACTOR, NO_DEADLINE,
                Retry::isIoFailure, List.of(), Clock.systemClock());
    }

    private static boolean isIoFailure(Throwable error) {
        return error instanceof IOException || error instanceof UncheckedIOException;
    }

    /**
     * Maximum number of attempts, including the first one — {@code withMaxAttempts(1)} disables
     * retrying entirely. Must be at least 1. Default: 3.
     */
    public Retry withMaxAttempts(int maxAttempts) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * Delay before the first retry attempt. Subsequent delays grow from this base according to
     * {@link #withBackoffMultiplier}. Must be at least 0. Default: 100ms.
     */
    public Retry withInitialDelay(Duration initialDelay) {
        return new Retry(name, maxAttempts, nonNegativeNanos(initialDelay, "initialDelay"),
                backoffMultiplier, maxDelayNanos, jitterFactor, overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * Factor each backoff delay is multiplied by after every failed attempt, producing
     * exponential growth from {@link #withInitialDelay(Duration)}. Must be at least 1.0 (1.0 means a
     * constant delay, no growth). Default: 2.0.
     */
    public Retry withBackoffMultiplier(double multiplier) {
        return new Retry(name, maxAttempts, initialDelayNanos, multiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * Cap every backoff delay (including the initial one, after jitter) at the given value,
     * preventing unbounded exponential growth. Delays above the cap are clamped, not rejected.
     */
    public Retry withMaxDelay(Duration maxDelay) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier,
                nonNegativeNanos(maxDelay, "maxDelay"), jitterFactor,
                overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * Randomize each backoff delay uniformly within {@code [delay * (1 - factor), delay * (1 + factor)]}
     * to spread out retries from many clients that failed at the same moment (thundering herd).
     * A factor of 0.0 (the default) disables jitter; 1.0 allows anywhere from zero to double the delay.
     */
    public Retry withJitter(double jitterFactor) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * Bound the total wall-clock time this retry loop is willing to spend across all attempts and
     * backoff waits, measured from the first attempt. Checked only between attempts — never
     * preempts an attempt already in progress, which stays Timeout's responsibility. Once the
     * deadline has passed, the loop stops as if the attempt budget were exhausted (emits
     * {@link RetryEvent.Exhausted} and throws {@link RetryExhaustedException}), even if
     * {@code maxAttempts} has not been reached yet. Disabled (uncapped) by default.
     */
    public Retry withOverallDeadline(Duration overallDeadline) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                nonNegativeNanos(overallDeadline, "overallDeadline"), shouldRetry, listeners, clock);
    }

    /** The duration in nanoseconds, capped at {@code Long.MAX_VALUE} (about 292 years). */
    private static long nonNegativeNanos(Duration duration, String option) {
        Objects.requireNonNull(duration, () -> option + " must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException(option + " must be >= 0");
        }
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Decide, for each thrown exception, whether it is worth retrying. Evaluated once per failed
     * attempt, before the attempt count and deadline are checked. If the predicate itself throws,
     * that is logged as a warning and treated as {@code false} — a broken predicate rejects the
     * retry instead of replacing the real exception. Default: retries only {@code IOException}
     * and {@code UncheckedIOException} (and their subclasses). A custom predicate replaces that
     * default entirely, so it must match {@code UncheckedIOException} itself if I/O failures
     * should still be retried.
     */
    public Retry withShouldRetry(Predicate<Throwable> predicate) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, predicate, listeners, clock);
    }

    /**
     * Add a listener notified of every {@link RetryEvent} emitted by this instance. Listener
     * exceptions are logged and otherwise ignored — a broken listener never affects the outcome.
     */
    public Retry withListener(ResilienceEvent.Listener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        var newListeners = new ArrayList<>(listeners);
        newListeners.add(listener);
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, shouldRetry, newListeners, clock);
    }

    /**
     * Use a custom {@link Clock} instead of the system clock, e.g. a manual/virtual clock in tests
     * to make backoff assertions deterministic and instant.
     */
    public Retry withClock(Clock clock) {
        return new Retry(name, maxAttempts, initialDelayNanos, backoffMultiplier, maxDelayNanos, jitterFactor,
                overallDeadlineNanos, shouldRetry, listeners, clock);
    }

    /**
     * The name identifying this retry instance, used in events.
     */
    public String name() {
        return name;
    }

    /**
     * The configured maximum number of attempts, including the first one.
     */
    public int maxAttempts() {
        return maxAttempts;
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
     * True once {@link #withOverallDeadline(Duration)} has been configured, telling Policy this
     * Retry already caps its own total duration.
     */
    @Override
    public boolean hasOwnDeadline() {
        return overallDeadlineNanos != NO_DEADLINE;
    }

    @Override
    public <T> T call(Operation<T> operation) throws ResilientException {
        var result = execute(operation);
        return switch (result.outcome()) {
            case Outcome.Success<T>(T value) -> value;
            // execute() never produces TimedOut (an inner Timeout pattern surfaces as a Failure
            // cause instead); the case exists only for exhaustiveness over the sealed Outcome.
            case Outcome.TimedOut<T>(Duration timeout) -> throw new ResilientTimeoutException(timeout);
            case Outcome.Failure<T>(Throwable cause) -> throw switch (result.failureKind()) {
                case REJECTED -> new RetryRejectedException(result.attempts(), cause);
                case INTERRUPTED -> new RetryInterruptedException(result.attempts(), cause);
                case EXHAUSTED -> new RetryExhaustedException(result.attempts(), cause);
            };
        };
    }

    @Override
    public <T> Outcome<T> outcome(Operation<T> operation) {
        return execute(operation).outcome();
    }

    /**
     * Runs the retry loop once, returning both the outcome and the number of attempts made.
     * The attempt count is needed by {@link #call} to build one of the three Retry exceptions;
     * {@code failureKind} tells {@link #call} which one applies.
     */
    private <T> ExecutionResult<T> execute(Operation<T> operation) {
        long delayNanos = initialDelayNanos;
        var startNanos = clock.nanoTime();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                var result = operation.execute();
                emit(new RetryEvent.Success(clock.instant(), name, attempt));
                return new ExecutionResult<>(new Outcome.Success<>(result), attempt, FailureKind.EXHAUSTED);
            } catch (Exception e) {
                Optional<ExecutionResult<T>> failureResult =
                        handleFailedAttempt(e, attempt, startNanos, delayNanos);
                if (failureResult.isPresent()) {
                    return failureResult.get();
                }
                delayNanos = Math.min((long) (delayNanos * backoffMultiplier), maxDelayNanos);
            }
        }

        throw new AssertionError("Loop must always return");
    }

    /**
     * Reacts to a single failed attempt: emits {@link RetryEvent.AttemptFailed}, then decides
     * whether the retry loop must stop here (Rejected, Exhausted, or Interrupted) or continue.
     * An empty result means the caller should grow the backoff delay and try again.
     */
    private <T> Optional<ExecutionResult<T>> handleFailedAttempt(Exception e, int attempt, long startNanos,
                                                               long delayNanos) {
        emit(new RetryEvent.AttemptFailed(clock.instant(), name, attempt, e));

        // shouldRetry is evaluated before the attempt count and deadline: a non-retryable
        // exception is Rejected even on the last attempt, not misreported as Exhausted.
        if (!testShouldRetry(e)) {
            emit(new RetryEvent.Rejected(clock.instant(), name, attempt, e));
            return Optional.of(new ExecutionResult<>(new Outcome.Failure<>(e), attempt, FailureKind.REJECTED));
        }

        if (attempt == maxAttempts || deadlineExceeded(startNanos)) {
            return Optional.of(exhausted(attempt, e));
        }

        var waitNanos = Math.min(applyJitter(delayNanos), maxDelayNanos);
        if (backoffReachesDeadline(startNanos, waitNanos)) {
            return Optional.of(exhausted(attempt, e));
        }

        try {
            sleep(waitNanos);
        } catch (InterruptedDuringBackoff interrupted) {
            emit(new RetryEvent.Interrupted(clock.instant(), name, attempt, e));
            return Optional.of(new ExecutionResult<>(new Outcome.Failure<>(e), attempt, FailureKind.INTERRUPTED));
        }

        // Re-check deadline after sleep: if it passed, stop immediately without attempting another
        // operation — the overall deadline bounds total time spent, so a wait that itself crosses
        // the deadline must not be followed by yet another attempt.
        if (deadlineExceeded(startNanos)) {
            return Optional.of(exhausted(attempt, e));
        }

        return Optional.empty();
    }

    private <T> ExecutionResult<T> exhausted(int attempt, Exception e) {
        emit(new RetryEvent.Exhausted(clock.instant(), name, attempt, e));
        return new ExecutionResult<>(new Outcome.Failure<>(e), attempt, FailureKind.EXHAUSTED);
    }

    /**
     * Whether {@link #overallDeadlineNanos} (if configured) has already elapsed since the first
     * attempt. Always false when the deadline is disabled (the default).
     */
    private boolean deadlineExceeded(long startNanos) {
        var remaining = remainingNanos(startNanos);
        return remaining.isPresent() && remaining.getAsLong() <= 0;
    }

    /**
     * Whether sleeping {@code waitNanos} from now would reach or pass the overall deadline, in
     * which case no further attempt can start in time and the wait would only be wasted.
     */
    private boolean backoffReachesDeadline(long startNanos, long waitNanos) {
        var remaining = remainingNanos(startNanos);
        return remaining.isPresent() && waitNanos >= remaining.getAsLong();
    }

    /** Nanoseconds left before the overall deadline, or empty when it is disabled. */
    private OptionalLong remainingNanos(long startNanos) {
        if (overallDeadlineNanos == NO_DEADLINE) {
            return OptionalLong.empty();
        }
        var elapsed = clock.nanoTime() - startNanos;
        return OptionalLong.of(overallDeadlineNanos - elapsed);
    }

    private record ExecutionResult<T>(Outcome<T> outcome, int attempts, FailureKind failureKind) {}

    /** Outcomes for {@link #execute}: which of the three Retry exceptions {@link #call} should throw. */
    private enum FailureKind { EXHAUSTED, REJECTED, INTERRUPTED }

    /**
     * Shifts the delay by a uniformly random offset in {@code [-delay * jitterFactor, +delay * jitterFactor]}.
     */
    private long applyJitter(long delayNanos) {
        var bound = (long) (delayNanos * jitterFactor);
        if (bound <= 0) {
            return delayNanos;
        }
        // Clamp bound so delayNanos + bound cannot overflow Long.MAX_VALUE when delayNanos is extreme
        // and jitterFactor = 1.0.
        bound = Math.min(bound, Long.MAX_VALUE - delayNanos);
        return delayNanos + ThreadLocalRandom.current().nextLong(-bound, bound + 1);
    }

    private void sleep(long nanos) {
        try {
            clock.sleep(Duration.ofNanos(nanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedDuringBackoff();
        }
    }

    /**
     * Internal control-flow signal only — never exposed to callers. Carries no message or cause;
     * {@link #execute} already holds the real failure ({@code e}) that becomes the
     * {@link RetryInterruptedException} cause once caught.
     */
    private static final class InterruptedDuringBackoff extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        InterruptedDuringBackoff() {
            super(null, null, false, false);
        }
    }

    /**
     * A throwing {@code shouldRetry} is logged, not thrown: a bad user predicate must not escape
     * {@code outcome()}, which is documented to never throw.
     */
    private boolean testShouldRetry(Throwable e) {
        try {
            return shouldRetry.test(e);
        } catch (Exception ex) {
            log.warn("shouldRetry threw while testing {}", e.getClass().getSimpleName(), ex);
            return false;
        }
    }

    /** Listener exceptions are logged, not thrown: a bad listener must not affect the outcome. */
    private void emit(RetryEvent event) {
        for (var listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (Exception ex) {
                log.warn("Listener threw while handling {}", event, ex);
            }
        }
    }
}

package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serial;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry pattern: execute an operation, retrying on failure up to maxAttempts.
 * Supports exponential backoff with an optional max-delay cap and jitter, and
 * conditional retry (filter which exceptions to retry).
 *
 * Thread-safe: create it once and share it.
 */
public final class Retry implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(Retry.class);
    private static final long NO_DEADLINE = -1;

    private final String name;
    private final RetryConfig config;
    private final long maxDelayNanos;
    private final long overallDeadlineNanos;
    private final EventEmitter<RetryEvent> events = new EventEmitter<>(log);
    private final Clock clock;

    private Retry(String name, RetryConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.maxDelayNanos = config.maxDelay().map(Retry::saturatedNanos).orElse(Long.MAX_VALUE);
        this.overallDeadlineNanos = config.overallDeadline().map(Retry::saturatedNanos).orElse(NO_DEADLINE);
        this.clock = config.clock();
    }

    /** The duration in nanoseconds, capped at {@code Long.MAX_VALUE} (about 292 years). */
    private static long saturatedNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * A Retry with the default configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
     */
    public static Retry of(String name) {
        return new Retry(name, RetryConfig.defaults());
    }

    /**
     * A Retry with the given configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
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
        long delayNanos = saturatedNanos(config.initialDelay());
        var startNanos = clock.nanoTime();

        for (int attempt = 1; attempt <= config.maxAttempts(); attempt++) {
            try {
                var result = operation.execute();
                events.emit(new RetryEvent.Success(clock.instant(), name, attempt));
                return new ExecutionResult<>(new Outcome.Success<>(result), attempt, FailureKind.EXHAUSTED);
            } catch (Exception e) {
                Optional<ExecutionResult<T>> failureResult =
                        handleFailedAttempt(e, attempt, startNanos, delayNanos);
                if (failureResult.isPresent()) {
                    return failureResult.get();
                }
                delayNanos = Math.min((long) (delayNanos * config.backoffMultiplier()), maxDelayNanos);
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
        events.emit(new RetryEvent.AttemptFailed(clock.instant(), name, attempt, e));

        // shouldRetry is evaluated before the attempt count and deadline: a non-retryable
        // exception is Rejected even on the last attempt, not misreported as Exhausted.
        if (!testShouldRetry(e)) {
            events.emit(new RetryEvent.Rejected(clock.instant(), name, attempt, e));
            return Optional.of(new ExecutionResult<>(new Outcome.Failure<>(e), attempt, FailureKind.REJECTED));
        }

        if (attempt == config.maxAttempts() || deadlineExceeded(startNanos)) {
            return Optional.of(exhausted(attempt, e));
        }

        var waitNanos = Math.min(applyJitter(delayNanos), maxDelayNanos);
        if (backoffReachesDeadline(startNanos, waitNanos)) {
            return Optional.of(exhausted(attempt, e));
        }

        try {
            sleep(waitNanos);
        } catch (InterruptedDuringBackoff interrupted) {
            events.emit(new RetryEvent.Interrupted(clock.instant(), name, attempt, e));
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
        events.emit(new RetryEvent.Exhausted(clock.instant(), name, attempt, e));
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
        var bound = (long) (delayNanos * config.jitterFactor());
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
            return config.shouldRetry().test(e);
        } catch (Exception ex) {
            log.warn("shouldRetry threw while testing {}", e.getClass().getSimpleName(), ex);
            return false;
        }
    }
}

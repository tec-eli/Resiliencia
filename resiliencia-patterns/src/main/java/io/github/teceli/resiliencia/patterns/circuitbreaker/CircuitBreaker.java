package io.github.teceli.resiliencia.patterns.circuitbreaker;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.RetryException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Predicate;

/**
 * CircuitBreaker pattern: track recent call outcomes in a sliding window and stop calling a
 * failing or slow downstream once the failure or slow-call rate crosses its threshold,
 * rejecting calls immediately instead of piling more load onto something already struggling.
 *
 * Holds live state (the current {@link CircuitState} and its sliding window). Immutable in
 * configuration and thread-safe by design — share one instance across all callers that must
 * observe the same outcomes. Each {@code withX} method returns a new, independent CircuitBreaker,
 * starting back in the Closed state with an empty window.
 */
public final class CircuitBreaker implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

    private final String name;
    private final double failureRateThreshold;
    private final double slowCallRateThreshold;
    private final Duration slowCallDurationThreshold; // null means no call is ever slow
    private final int slidingWindowSize;
    private final Duration waitDurationInOpenState;
    private final int permittedCallsInHalfOpenState;
    private final Duration maxWaitDurationInHalfOpenState;
    private final List<Class<? extends Throwable>> recordOn;
    private final List<Class<? extends Throwable>> ignoreOn;
    private final Predicate<Object> recordOnResult;
    private final List<ResilienceEvent.Listener> listeners;
    private final Clock clock;

    private final AtomicReference<StateSlot> current;

    private static final double MIN_RATE_THRESHOLD = 0.0;
    private static final double MAX_RATE_THRESHOLD = 1.0;
    private static final double DEFAULT_FAILURE_RATE_THRESHOLD = 0.5;
    private static final double DEFAULT_SLOW_CALL_RATE_THRESHOLD = 1.0;
    private static final int DEFAULT_SLIDING_WINDOW_SIZE = 10;
    private static final Duration DEFAULT_WAIT_DURATION_IN_OPEN_STATE = Duration.ofSeconds(60);
    private static final Duration DEFAULT_MAX_WAIT_DURATION_IN_HALF_OPEN_STATE = Duration.ofSeconds(60);
    private static final int DEFAULT_PERMITTED_CALLS_IN_HALF_OPEN_STATE = 3;
    private static final List<Class<? extends Throwable>> CAPACITY_REJECTIONS =
        List.of(BulkheadFullException.class, RateLimiterException.class);

    private CircuitBreaker(String name, double failureRateThreshold, double slowCallRateThreshold,
                           Duration slowCallDurationThreshold, int slidingWindowSize,
                           Duration waitDurationInOpenState, int permittedCallsInHalfOpenState,
                           Duration maxWaitDurationInHalfOpenState, List<Class<? extends Throwable>> recordOn,
                           List<Class<? extends Throwable>> ignoreOn,
                           Predicate<Object> recordOnResult, List<ResilienceEvent.Listener> listeners, Clock clock) {
        Objects.requireNonNull(name, "name must not be null");
        if (!(failureRateThreshold > MIN_RATE_THRESHOLD && failureRateThreshold <= MAX_RATE_THRESHOLD)) {
            throw new IllegalArgumentException("failureRateThreshold must be between 0.0 (exclusive) and 1.0");
        }
        if (!(slowCallRateThreshold > MIN_RATE_THRESHOLD && slowCallRateThreshold <= MAX_RATE_THRESHOLD)) {
            throw new IllegalArgumentException("slowCallRateThreshold must be between 0.0 (exclusive) and 1.0");
        }
        if (slidingWindowSize < 1) {
            throw new IllegalArgumentException("slidingWindowSize must be >= 1");
        }
        if (slowCallDurationThreshold != null && slowCallDurationThreshold.isNegative()) {
            throw new IllegalArgumentException("slowCallDurationThreshold must be >= 0");
        }
        Objects.requireNonNull(waitDurationInOpenState, "waitDurationInOpenState must not be null");
        if (waitDurationInOpenState.isNegative()) {
            throw new IllegalArgumentException("waitDurationInOpenState must be >= 0");
        }
        if (permittedCallsInHalfOpenState < 1) {
            throw new IllegalArgumentException("permittedCallsInHalfOpenState must be >= 1");
        }
        Objects.requireNonNull(maxWaitDurationInHalfOpenState, "maxWaitDurationInHalfOpenState must not be null");
        if (maxWaitDurationInHalfOpenState.isNegative() || maxWaitDurationInHalfOpenState.isZero()) {
            throw new IllegalArgumentException("maxWaitDurationInHalfOpenState must be > 0");
        }
        Objects.requireNonNull(recordOn, "recordOn must not be null");
        Objects.requireNonNull(ignoreOn, "ignoreOn must not be null");
        Objects.requireNonNull(recordOnResult, "recordOnResult must not be null");
        Objects.requireNonNull(clock, "clock must not be null");

        this.name = name;
        this.failureRateThreshold = failureRateThreshold;
        this.slowCallRateThreshold = slowCallRateThreshold;
        this.slowCallDurationThreshold = slowCallDurationThreshold;
        this.slidingWindowSize = slidingWindowSize;
        this.waitDurationInOpenState = waitDurationInOpenState;
        this.permittedCallsInHalfOpenState = permittedCallsInHalfOpenState;
        this.maxWaitDurationInHalfOpenState = maxWaitDurationInHalfOpenState;
        this.recordOn = List.copyOf(recordOn);
        this.ignoreOn = List.copyOf(ignoreOn);
        this.recordOnResult = recordOnResult;
        this.listeners = List.copyOf(listeners);
        this.clock = clock;
        this.current = new AtomicReference<>(
            new StateSlot(new CircuitState.Closed(), new SlidingWindow(slidingWindowSize)));
    }

    /**
     * A {@code CircuitBreaker} identified by {@code name}, starting Closed with the default
     * thresholds and window size. Refine via {@code withX} methods, e.g.
     * {@link #withFailureRateThreshold} to change when the circuit opens.
     */
    public static CircuitBreaker of(String name) {
        return new CircuitBreaker(name, DEFAULT_FAILURE_RATE_THRESHOLD, DEFAULT_SLOW_CALL_RATE_THRESHOLD,
            null, DEFAULT_SLIDING_WINDOW_SIZE, DEFAULT_WAIT_DURATION_IN_OPEN_STATE,
            DEFAULT_PERMITTED_CALLS_IN_HALF_OPEN_STATE, DEFAULT_MAX_WAIT_DURATION_IN_HALF_OPEN_STATE, List.of(),
            List.of(), result -> false, List.of(), Clock.systemClock());
    }

    /**
     * Fraction of recorded calls that must fail, once the sliding window is full, to open the
     * circuit. Must be between 0.0 (exclusive) and 1.0. Default: 0.5.
     */
    public CircuitBreaker withFailureRateThreshold(double failureRateThreshold) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * Fraction of recorded calls that must exceed {@link #withSlowCallDurationThreshold}, once
     * the sliding window is full, to open the circuit. Must be between 0.0 (exclusive) and 1.0.
     * Default: 1.0 (slow calls alone never open the circuit unless every call is slow).
     */
    public CircuitBreaker withSlowCallRateThreshold(double slowCallRateThreshold) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * What counts as a slow call: a call taking longer than this. Must be at least zero.
     * Default: no limit — no call is ever counted as slow.
     */
    public CircuitBreaker withSlowCallDurationThreshold(Duration slowCallDurationThreshold) {
        Objects.requireNonNull(slowCallDurationThreshold, "slowCallDurationThreshold must not be null");
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold,
            slowCallDurationThreshold, slidingWindowSize, waitDurationInOpenState,
            permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn, recordOnResult, listeners, clock);
    }

    /**
     * Number of most recent calls used to compute the failure and slow-call rates. Thresholds
     * are only evaluated once this many calls have been recorded. Default: 10.
     */
    public CircuitBreaker withSlidingWindowSize(int slidingWindowSize) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * How long the circuit stays Open before moving to HalfOpen to try test calls again.
     * Must be at least zero. Default: 60 seconds.
     */
    public CircuitBreaker withWaitDurationInOpenState(Duration waitDurationInOpenState) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * Number of test calls allowed through while HalfOpen. All must succeed for the circuit to
     * close; any failure reopens it. Default: 3.
     */
    public CircuitBreaker withPermittedCallsInHalfOpenState(int permittedCallsInHalfOpenState) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * How long to wait for the test calls once every HalfOpen permit has been issued, counted from
     * the last one. After that, the next call reopens the circuit. Must be greater than zero.
     * Default: 60 seconds.
     */
    public CircuitBreaker withMaxWaitDurationInHalfOpenState(Duration maxWaitDurationInHalfOpenState) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn, recordOnResult, listeners, clock);
    }

    /**
     * Exception types that count as failures. Default: any {@code Exception}. A type also
     * listed in {@link #withIgnoreOn} is not recorded — ignoreOn takes precedence.
     */
    public CircuitBreaker withRecordOn(List<Class<? extends Throwable>> recordOn) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * Exception types that are never recorded as failures, even if also matched by
     * {@link #withRecordOn}.
     */
    public CircuitBreaker withIgnoreOn(List<Class<? extends Throwable>> ignoreOn) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * Predicate evaluated against a successful return value of type {@code resultType} to record it
     * as a failure anyway, even though no exception was thrown — e.g. an HTTP client returning a 200
     * with an error body. A result of any other type, or {@code null}, is never tested and counts as
     * successful. If the predicate itself throws, that is logged as a warning and treated as
     * {@code false} — a broken predicate never turns a successful call into a reported failure.
     * Each call replaces the previously configured predicate.
     * Default: no result is ever recorded as a failure.
     */
    public <R> CircuitBreaker withRecordOnResult(Class<R> resultType, Predicate<? super R> recordOnResult) {
        Objects.requireNonNull(resultType, "resultType must not be null");
        Objects.requireNonNull(recordOnResult, "recordOnResult must not be null");
        Predicate<Object> typedPredicate = result ->
            resultType.isInstance(result) && recordOnResult.test(resultType.cast(result));
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            typedPredicate, listeners, clock);
    }

    /**
     * Add a listener notified of every {@link CircuitBreakerEvent} emitted by this instance.
     * Listener exceptions are logged and otherwise ignored — a broken listener never affects the
     * outcome.
     */
    public CircuitBreaker withListener(ResilienceEvent.Listener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        var newListeners = new ArrayList<>(listeners);
        newListeners.add(listener);
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, newListeners, clock);
    }

    /**
     * Use a custom {@link Clock} instead of the system clock, e.g. a manual/virtual clock in
     * tests to make wait-duration and half-open transition assertions deterministic and instant.
     */
    public CircuitBreaker withClock(Clock clock) {
        return new CircuitBreaker(name, failureRateThreshold, slowCallRateThreshold, slowCallDurationThreshold,
            slidingWindowSize, waitDurationInOpenState, permittedCallsInHalfOpenState,
            maxWaitDurationInHalfOpenState, recordOn, ignoreOn,
            recordOnResult, listeners, clock);
    }

    /**
     * The current state, computed fresh on each call: for {@link CircuitState.Open}, the
     * returned {@code remainingWait} reflects the time left until a HalfOpen test call is
     * attempted, not the originally configured {@code waitDurationInOpenState}.
     *
     * <p>For {@link CircuitState.HalfOpen}, {@code permitsIssued} and {@code successes} are read
     * from two independent atomics, not under a single lock, so this is a best-effort,
     * non-atomic snapshot: a concurrent test call can complete between the two reads, meaning the
     * pair of values returned may never have existed together at any single instant.
     */
    public CircuitState state() {
        var slot = current.get();
        return switch (slot.publicState) {
            case CircuitState.Closed closed -> closed;
            case CircuitState.HalfOpen halfOpen ->
                new CircuitState.HalfOpen(slot.permitsIssued.get(), slot.successes.get());
            case CircuitState.Open open -> {
                var remaining = Duration.ofNanos(Math.max(0, remainingOpenNanos(slot)));
                yield new CircuitState.Open(open.openedAt(), remaining);
            }
        };
    }

    /**
     * Nanoseconds left until a HalfOpen test call becomes due. Measured on the monotonic clock
     * so a system time adjustment can't stretch or shrink the open wait; a wait too long for a
     * {@code long} of nanoseconds is clamped, which only means the circuit never transitions early.
     */
    private long remainingOpenNanos(StateSlot openSlot) {
        long waitNanos;
        try {
            waitNanos = waitDurationInOpenState.toNanos();
        } catch (ArithmeticException e) {
            waitNanos = Long.MAX_VALUE;
        }
        return waitNanos - (clock.nanoTime() - openSlot.openedAtNanos);
    }

    @Override
    public PatternKind patternKind() {
        return PatternKind.CIRCUIT_BREAKER;
    }

    @Override
    public String patternName() {
        return "circuit-breaker";
    }

    @Override
    public <T> T call(Operation<T> operation) throws ResilientException {
        return switch (outcome(operation)) {
            case Outcome.Success<T>(T value) -> value;
            // outcome() never produces TimedOut; the case exists only for exhaustiveness
            // over the sealed Outcome.
            case Outcome.TimedOut<T>(var timeout) -> throw new ResilientTimeoutException(timeout);
            case Outcome.Failure<T>(RuntimeException cause) -> throw cause;
            case Outcome.Failure<T>(Throwable cause) ->
                    throw new ResilientException("Operation failed inside circuit breaker", cause);
        };
    }

    @Override
    public <T> Outcome<T> outcome(Operation<T> operation) {
        var admission = tryAcquirePermission();
        if (admission.rejection() != null) {
            return new Outcome.Failure<>(admission.rejection());
        }
        var admittedBy = admission.slot();
        var startNanos = clock.nanoTime();
        // Only the operation runs inside this try: recording happens outside it, so an Error
        // thrown while recording (e.g. by a listener) can never be caught here and recorded a
        // second time as a failure.
        T result;
        try {
            result = operation.execute();
        } catch (Exception e) {
            if (isIgnored(e) || wasCancelled()) {
                releaseHalfOpenPermit(admittedBy);
            } else {
                recordOutcome(admittedBy, isFailure(e), startNanos);
            }
            return new Outcome.Failure<>(e);
        } catch (Error e) {
            // Not wrapped into Outcome, consistent with Timeout: an Error is not a business
            // outcome. Still recorded as a failed test call so a HalfOpen permit consumed
            // above is resolved instead of leaking the circuit's HalfOpen budget forever.
            recordOutcome(admittedBy, true, startNanos);
            throw e;
        }
        recordSuccessfulCall(admittedBy, result, startNanos);
        return new Outcome.Success<>(result);
    }

    /**
     * Records a call whose operation returned normally, as a failure only if {@code recordOnResult}
     * says so. A predicate throwing an {@code Error} is treated as {@code false}, the same as one
     * throwing an {@code Exception}: the call is still recorded as successful, resolving any
     * HalfOpen permit it holds, before the {@code Error} propagates.
     */
    private void recordSuccessfulCall(StateSlot admittedBy, Object result, long startNanos) {
        boolean failed;
        try {
            failed = testRecordOnResult(result);
        } catch (Error e) {
            recordOutcome(admittedBy, false, startNanos);
            throw e;
        }
        recordOutcome(admittedBy, failed, startNanos);
    }

    /**
     * Whether a thrown exception is never recorded. A full bulkhead or an exhausted rate limit
     * means the call never reached the downstream, so it says nothing about its health. Both
     * that rule and {@code ignoreOn} take precedence over {@code recordOn}. An ignored call is
     * neither a success nor a failure, so it stays out of the window, emits no
     * {@code CallRecorded} and never evaluates a transition.
     */
    private boolean isIgnored(Throwable thrown) {
        return matches(ignoreOn, thrown) || matches(CAPACITY_REJECTIONS, thrown);
    }

    /**
     * Whether the failed call was cancelled by its caller, which says nothing about the downstream.
     * An interrupt sent by an enclosing deadline is not a cancellation: the downstream was too slow,
     * and ignoring that would keep the circuit closed in front of a hung service.
     */
    private static boolean wasCancelled() {
        return Thread.currentThread().isInterrupted() && !DeadlineScope.isExpired();
    }

    /**
     * Gives back the HalfOpen permit an ignored call consumed, so another call can be the test
     * call. Without this, a HalfOpen episode whose permits all went to ignored calls would
     * reject every call forever. A call from an older generation holds no permit of the current
     * one, so there is nothing to give back.
     *
     * <p>The generation check and the decrement are not one atomic step; a transition landing
     * between them makes the decrement hit a slot that is already dead, which nothing reads
     * again, so the new generation's permit budget is never affected.
     */
    private void releaseHalfOpenPermit(StateSlot admittedBy) {
        if (admittedBy.publicState instanceof CircuitState.HalfOpen && current.get() == admittedBy) {
            admittedBy.permitsIssued.decrementAndGet();
        }
    }

    /**
     * Whether a thrown, non-ignored exception counts as a failure for rate purposes. When
     * {@code recordOn} is empty (the default), any exception counts — {@code outcome()} only
     * calls this for {@code Exception}, never {@code Error}, so there is no need to
     * special-case it here.
     */
    private boolean isFailure(Throwable thrown) {
        if (!recordOn.isEmpty()) {
            return matches(recordOn, thrown);
        }
        return true;
    }

    /**
     * Whether {@code thrown}, or the failure a Retry wrapped into it, is one of {@code types}. A
     * breaker around a Retry only ever sees the wrapper, while the lists name the operation's own
     * exceptions.
     */
    private static boolean matches(List<Class<? extends Throwable>> types, Throwable thrown) {
        for (var candidate = thrown; candidate != null; candidate = retriedFailure(candidate)) {
            var current = candidate;
            if (types.stream().anyMatch(type -> type.isInstance(current))) {
                return true;
            }
        }
        return false;
    }

    private static Throwable retriedFailure(Throwable thrown) {
        return thrown instanceof RetryException retry ? retry.getCause() : null;
    }

    /**
     * Decide whether a call may proceed given the current state: always in Closed, never in
     * Open until {@code waitDurationInOpenState} has elapsed (which flips the state to HalfOpen
     * and retries), and up to {@code permittedCallsInHalfOpenState} times while HalfOpen.
     * A permitted call carries the {@link StateSlot} that admitted it, so its outcome can later be
     * attributed to that generation only; a rejected one carries the exception to fail with.
     */
    private Admission tryAcquirePermission() {
        var slot = current.get();
        return switch (slot.publicState) {
            case CircuitState.Closed c -> Admission.permitted(slot);
            case CircuitState.Open open -> {
                var remaining = remainingOpenNanos(slot);
                if (remaining > 0) {
                    emit(new CircuitBreakerEvent.Rejected(
                        clock.instant(), name, CircuitBreakerEvent.RejectingPhase.OPEN));
                    yield Admission.rejected(CircuitBreakerOpenException.forOpenState(
                        name, open.openedAt(), Duration.ofNanos(remaining)));
                }
                if (current.compareAndSet(slot, new StateSlot(new CircuitState.HalfOpen(0, 0), slot.window))) {
                    emit(new CircuitBreakerEvent.HalfOpened(clock.instant(), name));
                }
                yield tryAcquirePermission();
            }
            case CircuitState.HalfOpen halfOpen -> {
                // Re-reads current every iteration and re-validates the permit CAS against it,
                // so a stale slot from before a concurrent transition can never grant a permit.
                while (true) {
                    var currentSlot = current.get();
                    if (!(currentSlot.publicState instanceof CircuitState.HalfOpen)) {
                        yield tryAcquirePermission();
                    }
                    var issued = currentSlot.permitsIssued.get();
                    if (issued >= permittedCallsInHalfOpenState) {
                        var waited = Duration.ofNanos(clock.nanoTime() - currentSlot.lastPermitAtNanos);
                        if (waited.compareTo(maxWaitDurationInHalfOpenState) >= 0) {
                            open(currentSlot, CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
                            yield tryAcquirePermission();
                        }
                        emit(new CircuitBreakerEvent.Rejected(
                            clock.instant(), name, CircuitBreakerEvent.RejectingPhase.HALF_OPEN));
                        yield Admission.rejected(CircuitBreakerOpenException.forHalfOpenState(name));
                    }
                    currentSlot.lastPermitAtNanos = clock.nanoTime();
                    if (currentSlot.permitsIssued.compareAndSet(issued, issued + 1)
                            && current.get() == currentSlot) {
                        yield Admission.permitted(currentSlot);
                    }
                }
            }
        };
    }

    /**
     * Record the outcome against the generation that admitted the call. A call that outlives its
     * generation (the circuit changed state while it ran) is stale: it still emits
     * {@code CallRecorded}, since the call really happened, but it never enters the sliding
     * window or evaluates a transition, so it can neither close nor reopen a newer generation
     * it never held a permit in. For a current call, the admitting state decides what changes:
     * Closed checks the rate thresholds, HalfOpen checks this single test call, and Open (another
     * thread just opened the circuit) has nothing left to evaluate.
     *
     * <p>The staleness check and the window write are not one atomic step, but the write goes to
     * the window of the admitting generation. A circuit that closes in between starts a new window,
     * so a late observation can't leak into it.
     */
    private void recordOutcome(StateSlot admittedBy, boolean failed, long startNanos) {
        var elapsed = Duration.ofNanos(clock.nanoTime() - startNanos);
        var slow = slowCallDurationThreshold != null && elapsed.compareTo(slowCallDurationThreshold) > 0;
        var stale = current.get() != admittedBy;
        if (!stale) {
            admittedBy.window.observe(failed, slow);
        }
        // The transition is evaluated even if a listener throws an Error here: skipping it would leave
        // a HalfOpen permit consumed but unresolved, and the circuit rejecting every later call.
        try {
            emit(new CircuitBreakerEvent.CallRecorded(
                clock.instant(), name, !failed, elapsed, current.get().window.failureRate()));
        } finally {
            if (!stale) {
                evaluateTransition(admittedBy, failed);
            }
        }
    }

    private void evaluateTransition(StateSlot admittedBy, boolean failed) {
        switch (admittedBy.publicState) {
            case CircuitState.Closed closed -> evaluateFailureThresholds(admittedBy);
            case CircuitState.HalfOpen halfOpen -> evaluateHalfOpenOutcome(admittedBy, failed);
            case CircuitState.Open open -> { /* another thread already opened it; nothing to do */ }
        }
    }

    /**
     * Open the circuit once the sliding window is full and either rate threshold is met or
     * exceeded. Failure rate is checked first: when both are met, the circuit still opens once,
     * reported as the failure-rate reason.
     */
    private void evaluateFailureThresholds(StateSlot slot) {
        var window = slot.window;
        if (!window.isFull()) {
            return;
        }
        if (window.failureRate() >= failureRateThreshold) {
            open(slot, CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
        } else if (window.slowCallRate() >= slowCallRateThreshold) {
            open(slot, CircuitBreakerEvent.Reason.SLOW_CALL_RATE_EXCEEDED);
        }
    }

    /**
     * HalfOpen ignores the sliding window entirely: any failed test call reopens the circuit
     * immediately, and it closes only once every permitted test call has succeeded.
     */
    private void evaluateHalfOpenOutcome(StateSlot slot, boolean failed) {
        if (failed) {
            open(slot, CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
            return;
        }
        if (slot.successes.incrementAndGet() >= permittedCallsInHalfOpenState) {
            close(slot);
        }
    }

    private void open(StateSlot from, CircuitBreakerEvent.Reason reason) {
        // Captured once so the Open state's openedAt and the Opened event's timestamp always
        // agree on the exact instant the circuit opened, instead of two separate clock reads.
        var openedAt = clock.instant();
        var openedAtNanos = clock.nanoTime();
        var openSlot = new StateSlot(
            new CircuitState.Open(openedAt, waitDurationInOpenState), from.window, openedAtNanos);
        if (current.compareAndSet(from, openSlot)) {
            emit(new CircuitBreakerEvent.Opened(openedAt, name, reason));
        }
    }

    /**
     * Transitions the circuit to Closed with an empty sliding window. The window is published by
     * the same compare-and-swap as the state, so no call can record into it before it is empty.
     */
    private void close(StateSlot from) {
        var closed = new StateSlot(new CircuitState.Closed(), new SlidingWindow(slidingWindowSize));
        if (current.compareAndSet(from, closed)) {
            emit(new CircuitBreakerEvent.Closed(clock.instant(), name, from.successes.get()));
        }
    }

    /**
     * A throwing {@code recordOnResult} is logged, not thrown: a bad user predicate must not turn
     * a successful call into a reported failure.
     */
    private boolean testRecordOnResult(Object result) {
        try {
            return recordOnResult.test(result);
        } catch (Exception ex) {
            log.warn("recordOnResult threw while testing a successful result", ex);
            return false;
        }
    }

    /** Listener exceptions are logged, not thrown: a bad listener must not affect the outcome. */
    private void emit(CircuitBreakerEvent event) {
        for (var listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (Exception ex) {
                log.warn("Listener threw while handling {}", event, ex);
            }
        }
    }

    /**
     * Observes the last {@code capacity} call outcomes to track failure and slow-call rates.
     * Thread-safe for concurrent recording and reading of metrics.
     */
    private static final class SlidingWindow {
        private final boolean[] failures;
        private final boolean[] slowCalls;
        private final int capacity;
        private int writeIndex = 0;
        private int filledCount = 0;
        private final StampedLock lock = new StampedLock();

        private SlidingWindow(int capacity) {
            this.capacity = capacity;
            this.failures = new boolean[capacity];
            this.slowCalls = new boolean[capacity];
        }

        void observe(boolean isFailure, boolean isSlow) {
            long stamp = lock.writeLock();
            try {
                failures[writeIndex] = isFailure;
                slowCalls[writeIndex] = isSlow;
                writeIndex = (writeIndex + 1) % capacity;
                if (filledCount < capacity) {
                    filledCount++;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        boolean isFull() {
            long stamp = lock.readLock();
            try {
                return filledCount == capacity;
            } finally {
                lock.unlockRead(stamp);
            }
        }

        double failureRate() {
            return computeRate(failures);
        }

        double slowCallRate() {
            return computeRate(slowCalls);
        }

        private double computeRate(boolean[] flags) {
            long stamp = lock.tryOptimisticRead();
            int fc = filledCount;
            int count = 0;
            for (int i = 0; i < fc; i++) {
                if (flags[i]) {
                    count++;
                }
            }

            if (!lock.validate(stamp)) {
                stamp = lock.readLock();
                try {
                    return rateOf(flags);
                } finally {
                    lock.unlockRead(stamp);
                }
            }
            return (fc == 0) ? 0.0 : (double) count / fc;
        }

        private double rateOf(boolean[] flags) {
            if (filledCount == 0) {
                return 0.0;
            }
            int count = 0;
            for (int i = 0; i < filledCount; i++) {
                if (flags[i]) {
                    count++;
                }
            }
            return (double) count / filledCount;
        }
    }

    /**
     * Result of {@link #tryAcquirePermission()}: exactly one of {@code slot} (the generation that
     * admitted the call) or {@code rejection} is non-null.
     */
    private record Admission(StateSlot slot, CircuitBreakerOpenException rejection) {
        static Admission permitted(StateSlot slot) {
            return new Admission(slot, null);
        }

        static Admission rejected(CircuitBreakerOpenException rejection) {
            return new Admission(null, rejection);
        }
    }

    /**
     * Single atomic source of truth for the state machine: pairs the public, immutable
     * {@link CircuitState} with the mutable HalfOpen counters, so a state transition and its
     * counters always change together in one CAS on {@link #current} — never as two separate
     * writes that another thread could observe half-done. The counters are only meaningful
     * while {@code publicState} is a {@link CircuitState.HalfOpen}; Closed and Open instances
     * simply carry unused, freshly-zeroed ones. Kept private so the immutable snapshot returned
     * by {@link #state()} is the only thing ever exposed outside the breaker.
     */
    private static final class StateSlot {
        private final CircuitState publicState;
        private final AtomicInteger permitsIssued = new AtomicInteger(0);
        private final AtomicInteger successes = new AtomicInteger(0);

        private final SlidingWindow window;
        private final long openedAtNanos;
        private volatile long lastPermitAtNanos;

        private StateSlot(CircuitState publicState, SlidingWindow window) {
            this(publicState, window, 0L);
        }

        private StateSlot(CircuitState publicState, SlidingWindow window, long openedAtNanos) {
            this.publicState = publicState;
            this.window = window;
            this.openedAtNanos = openedAtNanos;
        }
    }
}


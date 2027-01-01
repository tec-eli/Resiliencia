package io.github.teceli.resiliencia.patterns.circuitbreaker;

import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import io.github.teceli.resiliencia.patterns.internal.Failures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import java.util.function.IntSupplier;

/**
 * CircuitBreaker pattern: track recent call outcomes in a sliding window and stop calling a
 * failing or slow downstream once the failure or slow-call rate crosses its threshold,
 * rejecting calls immediately instead of piling more load onto something already struggling.
 *
 * <p>Holds live state (the current {@link CircuitState} and its sliding window) and is thread-safe:
 * create it once and share it across all callers that must observe the same outcomes.
 */
public final class CircuitBreaker extends Resilient {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

    private final String name;
    private final CircuitBreakerConfig config;
    private final EventEmitter<CircuitBreakerEvent> events = new EventEmitter<>(log);
    private final Clock clock;

    private final AtomicReference<StateSlot> current;

    private CircuitBreaker(String name, CircuitBreakerConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.clock = config.clock();
        this.current = new AtomicReference<>(
            new StateSlot(new CircuitState.Closed(), new SlidingWindow(config.slidingWindowSize())));
    }

    /**
     * A CircuitBreaker with the default configuration, starting Closed.
     *
     * @param name identifies this instance in events and rejections. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
     */
    public static CircuitBreaker of(String name) {
        return new CircuitBreaker(name, CircuitBreakerConfig.defaults());
    }

    /**
     * A CircuitBreaker with the given configuration, starting Closed.
     *
     * @param name identifies this instance in events and rejections. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
     */
    public static CircuitBreaker of(String name, CircuitBreakerConfig config) {
        return new CircuitBreaker(name, config);
    }

    /**
     * The name identifying this instance, used in events and rejections.
     */
    public String name() {
        return name;
    }

    /**
     * The options this instance was created with.
     */
    public CircuitBreakerConfig config() {
        return config;
    }

    /**
     * The events of this instance.
     */
    public EventStream<CircuitBreakerEvent> events() {
        return events;
    }

    /**
     * The fraction of failed calls in the current sliding window, between 0.0 and 1.0. It is 0.0
     * while the window is empty.
     */
    public double failureRate() {
        return current.get().window.failureRate();
    }

    /**
     * The current state, computed fresh on each call: for {@link CircuitState.Open}, the
     * returned {@code remainingWait} reflects the time left until a HalfOpen test call is
     * attempted, not the originally configured {@code waitDurationInOpenState}.
     *
     * <p>For {@link CircuitState.HalfOpen}, {@code permitsIssued} and {@code successfulTestCalls} are
     * read from two independent atomics, not under a single lock, so this is a best-effort,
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
            waitNanos = config.waitDurationInOpenState().toNanos();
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

    /**
     * {@inheritDoc}
     *
     * @throws CircuitBreakerOpenException if the circuit is Open, or HalfOpen with every test call
     *                                     already let through
     */
    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        Failures.throwIfInterrupted();
        var admission = tryAcquirePermission();
        if (admission.rejection() != null) {
            throw admission.rejection();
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
            var interrupted = Failures.isInterruption(e);
            // A cancelled caller says nothing about the downstream, but an expired deadline outside does:
            // ignoring it would keep the circuit closed in front of a hung service.
            if (isIgnored(e) || (interrupted && !DeadlineScope.isExpired())) {
                releaseHalfOpenPermit(admittedBy);
            } else {
                // The exception of an expired deadline is only the interruption, so recordOn can't judge it.
                recordOutcome(admittedBy, interrupted || isFailure(e), startNanos);
            }
            if (interrupted) {
                throw Failures.cancelled(e);
            }
            throw e;
        } catch (Throwable e) {
            // Recorded as a failed test call, so a HalfOpen permit consumed above is resolved
            // instead of leaking the circuit's HalfOpen budget forever.
            recordOutcome(admittedBy, true, startNanos);
            throw e;
        }
        recordSuccessfulCall(admittedBy, result, startNanos);
        return result;
    }

    /**
     * Records a call whose operation returned normally, as a failure only if {@code recordOnResult}
     * says so. A predicate throwing an {@code Error}, or any other {@code Throwable} that is not an
     * {@code Exception}, is treated as {@code false}, the same as one throwing an {@code Exception}: the
     * call is still recorded as successful, resolving any HalfOpen permit it holds, before it propagates.
     */
    private void recordSuccessfulCall(StateSlot admittedBy, Object result, long startNanos) {
        boolean failed;
        try {
            failed = testRecordOnResult(result);
        } catch (Throwable e) {
            recordOutcome(admittedBy, false, startNanos);
            throw e;
        }
        recordOutcome(admittedBy, failed, startNanos);
    }

    /**
     * Whether a thrown exception is never recorded. A rejected call, for example by a full bulkhead,
     * never reached the downstream, so it says nothing about its health. Both that rule and
     * {@code ignoreOn} take precedence over {@code recordOn}. An ignored call is neither a success nor
     * a failure, so it stays out of the window, emits no {@code CallRecorded} and never evaluates a
     * transition.
     */
    private boolean isIgnored(Throwable thrown) {
        return matches(config.ignoreOn(), thrown) || isRejectionWithoutHealthSignal(failureOf(thrown));
    }

    /**
     * An open circuit further in is the one rejection that does say something: it opened because its own
     * downstream is failing.
     */
    private static boolean isRejectionWithoutHealthSignal(Throwable failure) {
        return failure instanceof RejectedException && !(failure instanceof CircuitBreakerOpenException);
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
     * {@code recordOn} is empty (the default), any exception counts. It only filters the exceptions of
     * the operation, so an expired timeout or an open circuit further in counts even if it is not listed:
     * otherwise the circuit would stay closed in front of a hung service.
     */
    private boolean isFailure(Throwable thrown) {
        var failure = failureOf(thrown);
        return config.recordOn().isEmpty()
                || failure instanceof ResilientTimeoutException
                || failure instanceof CircuitBreakerOpenException
                || matches(config.recordOn(), thrown);
    }

    /** Whether the failure of the operation is one of {@code types}. */
    private static boolean matches(List<Class<? extends Exception>> types, Throwable thrown) {
        var failure = failureOf(thrown);
        return types.stream().anyMatch(type -> type.isInstance(failure));
    }

    /**
     * The failure of the operation. An inner pattern reports an interrupted operation as a
     * {@code CancelledException}, whose cause is that failure.
     */
    private static Throwable failureOf(Throwable thrown) {
        return thrown instanceof CancelledException && thrown.getCause() != null ? thrown.getCause() : thrown;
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
                    events.emit(new CircuitBreakerEvent.Rejected(
                        clock.instant(), name, CircuitBreakerEvent.RejectingPhase.OPEN));
                    yield Admission.rejected(CircuitBreakerOpenException.forOpenState(
                        name, open.openedAt(), Duration.ofNanos(remaining)));
                }
                if (current.compareAndSet(slot, new StateSlot(new CircuitState.HalfOpen(0, 0), slot.window))) {
                    events.emit(new CircuitBreakerEvent.HalfOpened(clock.instant(), name));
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
                    if (issued >= config.permittedCallsInHalfOpenState()) {
                        var waited = Duration.ofNanos(clock.nanoTime() - currentSlot.lastPermitAtNanos);
                        if (waited.compareTo(config.maxWaitDurationInHalfOpenState()) >= 0) {
                            open(currentSlot, CircuitBreakerEvent.Reason.HALF_OPEN_TIMEOUT);
                            yield tryAcquirePermission();
                        }
                        events.emit(new CircuitBreakerEvent.Rejected(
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
     * Closed checks the rate thresholds, HalfOpen checks the test calls, and Open (another thread just
     * opened the circuit) has nothing left to evaluate.
     *
     * <p>The staleness check and the window write are not one atomic step, but the write goes to
     * the window of the admitting generation. A circuit that closes in between starts a new window,
     * so a late observation can't leak into it.
     */
    private void recordOutcome(StateSlot admittedBy, boolean failed, long startNanos) {
        var elapsed = Duration.ofNanos(clock.nanoTime() - startNanos);
        var slow = config.slowCallDurationThreshold().filter(limit -> elapsed.compareTo(limit) > 0).isPresent();
        var stale = current.get() != admittedBy;
        if (!stale) {
            admittedBy.window.observe(failed, slow);
        }
        // The transition is evaluated even if a listener throws an Error here: skipping it would leave
        // a HalfOpen permit consumed but unresolved, and the circuit rejecting every later call.
        try {
            events.emit(new CircuitBreakerEvent.CallRecorded(
                clock.instant(), name, !failed, elapsed, current.get().window.failureRate()));
        } finally {
            if (!stale) {
                evaluateTransition(admittedBy, failed, slow);
            }
        }
    }

    private void evaluateTransition(StateSlot admittedBy, boolean failed, boolean slow) {
        switch (admittedBy.publicState) {
            case CircuitState.Closed closed -> evaluateFailureThresholds(admittedBy);
            case CircuitState.HalfOpen halfOpen -> evaluateHalfOpenOutcome(admittedBy, failed, slow);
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
        if (window.failureRate() >= config.failureRateThreshold()) {
            open(slot, CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
        } else if (window.slowCallRate() >= config.slowCallRateThreshold()) {
            open(slot, CircuitBreakerEvent.Reason.SLOW_CALL_RATE_EXCEEDED);
        }
    }

    /**
     * HalfOpen ignores the sliding window entirely: any failed test call reopens the circuit
     * immediately. Once every permitted test call has succeeded, it closes, unless too many of them were
     * slow: then the downstream has not recovered and the circuit reopens.
     */
    private void evaluateHalfOpenOutcome(StateSlot slot, boolean failed, boolean slow) {
        if (failed) {
            open(slot, CircuitBreakerEvent.Reason.TEST_CALL_FAILED);
            return;
        }
        // Counted before the success, so the call that completes the successes sees every slow one.
        if (slow) {
            slot.slowTestCalls.incrementAndGet();
        }
        var successes = slot.successes.incrementAndGet();
        if (successes < config.permittedCallsInHalfOpenState()) {
            return;
        }
        if ((double) slot.slowTestCalls.get() / successes >= config.slowCallRateThreshold()) {
            open(slot, CircuitBreakerEvent.Reason.SLOW_CALL_RATE_EXCEEDED);
        } else {
            close(slot);
        }
    }

    private void open(StateSlot from, CircuitBreakerEvent.Reason reason) {
        // Captured once so the Open state's openedAt and the Opened event's timestamp always
        // agree on the exact instant the circuit opened, instead of two separate clock reads.
        var openedAt = clock.instant();
        var openedAtNanos = clock.nanoTime();
        var openSlot = new StateSlot(
            new CircuitState.Open(openedAt, config.waitDurationInOpenState()), from.window, openedAtNanos);
        if (current.compareAndSet(from, openSlot)) {
            events.emit(new CircuitBreakerEvent.Opened(openedAt, name, reason));
        }
    }

    /**
     * Transitions the circuit to Closed with an empty sliding window. The window is published by
     * the same compare-and-swap as the state, so no call can record into it before it is empty.
     */
    private void close(StateSlot from) {
        var closed = new StateSlot(new CircuitState.Closed(), new SlidingWindow(config.slidingWindowSize()));
        if (current.compareAndSet(from, closed)) {
            events.emit(new CircuitBreakerEvent.Closed(clock.instant(), name, from.successes.get()));
        }
    }

    /**
     * A throwing {@code recordOnResult} is logged, not thrown: a bad user predicate must not turn
     * a successful call into a reported failure.
     */
    private boolean testRecordOnResult(Object result) {
        try {
            return config.recordOnResult().map(predicate -> predicate.test(result)).orElse(false);
        } catch (Exception ex) {
            log.warn("recordOnResult threw while testing a successful result", ex);
            return false;
        }
    }

    /**
     * Observes the last {@code capacity} call outcomes to track failure and slow-call rates.
     * Thread-safe for concurrent recording and reading of metrics. It keeps running totals, so the cost
     * of a call does not depend on the size of the window.
     */
    private static final class SlidingWindow {
        private final boolean[] failures;
        private final boolean[] slowCalls;
        private final int capacity;
        private int writeIndex = 0;
        private int filledCount = 0;
        private int failureCount = 0;
        private int slowCallCount = 0;
        private final StampedLock lock = new StampedLock();

        private SlidingWindow(int capacity) {
            this.capacity = capacity;
            this.failures = new boolean[capacity];
            this.slowCalls = new boolean[capacity];
        }

        void observe(boolean isFailure, boolean isSlow) {
            long stamp = lock.writeLock();
            try {
                // The oldest outcome leaves the window. A slot never written counts as neither.
                failureCount += toInt(isFailure) - toInt(failures[writeIndex]);
                slowCallCount += toInt(isSlow) - toInt(slowCalls[writeIndex]);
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
            return rate(() -> failureCount);
        }

        double slowCallRate() {
            return rate(() -> slowCallCount);
        }

        private double rate(IntSupplier count) {
            long stamp = lock.tryOptimisticRead();
            var rate = rateOf(count);
            if (lock.validate(stamp)) {
                return rate;
            }
            stamp = lock.readLock();
            try {
                return rateOf(count);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        private double rateOf(IntSupplier count) {
            return filledCount == 0 ? 0.0 : (double) count.getAsInt() / filledCount;
        }

        private static int toInt(boolean flag) {
            return flag ? 1 : 0;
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
        private final AtomicInteger slowTestCalls = new AtomicInteger(0);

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


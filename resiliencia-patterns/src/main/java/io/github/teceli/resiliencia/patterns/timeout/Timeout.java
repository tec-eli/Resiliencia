package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Timeout pattern: execute an operation on a virtual thread and bound how long the caller
 * waits for it. When the deadline passes and {@link #withCancelOnTimeout} is true (the default), the
 * worker thread is interrupted — a real cancellation signal, not polling. Either way the caller
 * gets a {@link ResilientTimeoutException} (or {@link Outcome.TimedOut} via {@link #outcome})
 * immediately once the deadline passes. Whether the operation actually stops depends on it
 * responding to interruption; the caller is unblocked either way.
 *
 * The deadline is enforced against real elapsed time; the {@link Clock} is used only for
 * event timestamps, so a manual clock in tests affects observability data, not the deadline.
 *
 * Immutable and reusable: each {@code withX} method returns a new, independently usable
 * {@code Timeout} instance rather than mutating this one.
 */
public final class Timeout implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(Timeout.class);
    private static final boolean DEFAULT_CANCEL_ON_TIMEOUT = true;

    private final String name;
    private final Duration timeout;
    private final boolean cancelOnTimeout;
    private final List<ResilienceEvent.Listener> listeners;
    private final Clock clock;

    private Timeout(String name, Duration timeout, boolean cancelOnTimeout,
                    List<ResilienceEvent.Listener> listeners, Clock clock) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        Objects.requireNonNull(clock, "clock must not be null");
        this.name = name;
        this.timeout = timeout;
        this.cancelOnTimeout = cancelOnTimeout;
        this.listeners = List.copyOf(listeners);
        this.clock = clock;
    }

    /**
     * A {@code Timeout} with the given deadline, ready to use as-is or refine further
     * via {@code withX} methods. There is no default duration: a timeout is always an
     * explicit business decision.
     *
     * @param name identifier used in every {@link TimeoutEvent} emitted by this instance. Not
     *             enforced unique across instances — there is no global registry to check against.
     */
    public static Timeout of(String name, Duration timeout) {
        return new Timeout(name, timeout, DEFAULT_CANCEL_ON_TIMEOUT, List.of(), Clock.systemClock());
    }

    /**
     * How long the caller waits before the operation is considered timed out. Must be positive.
     */
    public Timeout withTimeout(Duration timeout) {
        return new Timeout(name, timeout, cancelOnTimeout, listeners, clock);
    }

    /**
     * Whether the operation's virtual thread is interrupted when the deadline passes. Default:
     * true. Set to false to let the operation finish naturally in the background — the caller
     * still receives the timeout exception immediately either way — useful when the operation
     * holds resources that must be released cleanly rather than abandoned mid-interruption.
     */
    public Timeout withCancelOnTimeout(boolean cancelOnTimeout) {
        return new Timeout(name, timeout, cancelOnTimeout, listeners, clock);
    }

    /**
     * Add a listener notified of every {@link TimeoutEvent} emitted by this instance. Listener
     * exceptions are logged and otherwise ignored — a broken listener never affects the outcome.
     */
    public Timeout withListener(ResilienceEvent.Listener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        var newListeners = new ArrayList<>(listeners);
        newListeners.add(listener);
        return new Timeout(name, timeout, cancelOnTimeout, newListeners, clock);
    }

    /**
     * Use a custom {@link Clock} instead of the system clock for event timestamps.
     */
    public Timeout withClock(Clock clock) {
        return new Timeout(name, timeout, cancelOnTimeout, listeners, clock);
    }

    /**
     * The name identifying this timeout instance, used in events.
     */
    public String name() {
        return name;
    }

    /**
     * How long the caller waits before the operation is considered timed out.
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Whether the operation's thread is interrupted when the deadline passes.
     */
    public boolean cancelOnTimeout() {
        return cancelOnTimeout;
    }

    @Override
    public String patternName() {
        return "timeout";
    }

    @Override
    public PatternKind patternKind() {
        return PatternKind.TIMEOUT;
    }

    @Override
    public <T> T call(Operation<T> operation) throws ResilientException {
        return switch (outcome(operation)) {
            case Outcome.Success<T>(T value) -> value;
            case Outcome.TimedOut<T> timedOut -> throw new ResilientTimeoutException(timedOut.timeout());
            case Outcome.Failure<T>(RuntimeException cause) -> throw cause;
            case Outcome.Failure<T>(Throwable cause) ->
                    throw new ResilientException("Operation failed within timeout", cause);
        };
    }

    @Override
    public <T> Outcome<T> outcome(Operation<T> operation) {
        var startNanos = clock.nanoTime();
        var result = new AtomicReference<Outcome<T>>();
        var error = new AtomicReference<Error>();
        // Claimed once, by the worker when it finishes or by the caller when the deadline passes.
        var settled = new AtomicBoolean(false);
        var deadline = DeadlineScope.create();
        var worker = Thread.ofVirtual().name(TimeoutThreadNaming.next()).start(() -> {
            deadline.enter();
            try {
                result.set(new Outcome.Success<>(operation.execute()));
                emitAbandonedSuccess(!settled.compareAndSet(false, true));
            } catch (Exception e) {
                result.set(new Outcome.Failure<>(e));
                emitAbandonedFailure(!settled.compareAndSet(false, true), e);
            } catch (Error e) {
                // Do not wrap into Outcome: rethrown as-is on the caller's thread below,
                // once join() confirms the worker has finished.
                error.set(e);
                emitAbandonedFailure(!settled.compareAndSet(false, true), e);
            }
        });

        boolean finished;
        try {
            finished = worker.join(timeout);
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            return new Outcome.Failure<>(
                    new ResilientException("Interrupted while waiting for operation to complete", e));
        }

        if (!finished && settled.compareAndSet(false, true)) {
            if (cancelOnTimeout) {
                deadline.expire();
                worker.interrupt();
            }
            emit(new TimeoutEvent.TimedOut(clock.instant(), name, timeout));
            return new Outcome.TimedOut<>(timeout);
        }

        var caughtError = error.get();
        if (caughtError != null) {
            emit(new TimeoutEvent.Failed(clock.instant(), name, caughtError));
            throw caughtError;
        }

        var outcome = result.get();
        switch (outcome) {
            case Outcome.Success<T> success ->
                    emit(new TimeoutEvent.Succeeded(clock.instant(), name, Duration.ofNanos(clock.nanoTime() - startNanos)));
            case Outcome.Failure<T> failure -> emit(new TimeoutEvent.Failed(clock.instant(), name, failure.cause()));
            case Outcome.TimedOut<T> ignored -> { /* never produced by the worker */ }
        }
        return outcome;
    }

    /**
     * Emits {@code AbandonedWorkerSucceeded}, but only once the deadline has already passed —
     * otherwise the worker is still within budget and the caller's own path (once {@code join()}
     * confirms completion) emits the normal {@code Succeeded} event instead.
     */
    private void emitAbandonedSuccess(boolean timedOut) {
        if (timedOut) {
            emit(new TimeoutEvent.AbandonedWorkerSucceeded(clock.instant(), name));
        }
    }

    /** Same as {@link #emitAbandonedSuccess}, for a worker that threw instead. */
    private void emitAbandonedFailure(boolean timedOut, Throwable cause) {
        if (timedOut) {
            emit(new TimeoutEvent.AbandonedWorkerFailed(clock.instant(), name, cause));
        }
    }

    /** Listener exceptions are logged, not thrown: a bad listener must not affect the outcome. */
    private void emit(TimeoutEvent event) {
        for (var listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (Exception ex) {
                log.warn("Listener threw while handling {}", event, ex);
            }
        }
    }
}

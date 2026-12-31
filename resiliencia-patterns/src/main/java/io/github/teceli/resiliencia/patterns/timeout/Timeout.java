package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Timeout pattern: execute an operation on a virtual thread and bound how long the caller
 * waits for it. When the deadline passes, unless the configuration disables it, the
 * worker thread is interrupted — a real cancellation signal, not polling. Either way the caller
 * gets a {@link ResilientTimeoutException} (or {@link Outcome.TimedOut} via {@link #outcome})
 * immediately once the deadline passes. Whether the operation actually stops depends on it
 * responding to interruption; the caller is unblocked either way.
 *
 * The deadline is enforced against real elapsed time; the {@link Clock} is used only for
 * event timestamps, so a manual clock in tests affects observability data, not the deadline.
 *
 * Thread-safe: create it once and share it.
 */
public final class Timeout implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(Timeout.class);

    private final String name;
    private final TimeoutConfig config;
    private final EventEmitter<TimeoutEvent> events = new EventEmitter<>(log);
    private final Clock clock;

    private Timeout(String name, TimeoutConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.clock = config.clock();
    }

    /**
     * A Timeout with the given configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
     */
    public static Timeout of(String name, TimeoutConfig config) {
        return new Timeout(name, config);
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
    public TimeoutConfig config() {
        return config;
    }

    /**
     * The events of this instance.
     */
    public EventStream<TimeoutEvent> events() {
        return events;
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
            finished = worker.join(config.timeout());
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            return new Outcome.Failure<>(
                    new ResilientException("Interrupted while waiting for operation to complete", e));
        }

        if (!finished && settled.compareAndSet(false, true)) {
            if (config.cancelOnTimeout()) {
                deadline.expire();
                worker.interrupt();
            }
            events.emit(new TimeoutEvent.TimedOut(clock.instant(), name, config.timeout()));
            return new Outcome.TimedOut<>(config.timeout());
        }

        var caughtError = error.get();
        if (caughtError != null) {
            events.emit(new TimeoutEvent.Failed(clock.instant(), name, caughtError));
            throw caughtError;
        }

        var outcome = result.get();
        switch (outcome) {
            case Outcome.Success<T> success -> events.emit(new TimeoutEvent.Succeeded(
                    clock.instant(), name, Duration.ofNanos(clock.nanoTime() - startNanos)));
            case Outcome.Failure<T> failure ->
                    events.emit(new TimeoutEvent.Failed(clock.instant(), name, failure.cause()));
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
            events.emit(new TimeoutEvent.AbandonedWorkerSucceeded(clock.instant(), name));
        }
    }

    /** Same as {@link #emitAbandonedSuccess}, for a worker that threw instead. */
    private void emitAbandonedFailure(boolean timedOut, Throwable cause) {
        if (timedOut) {
            events.emit(new TimeoutEvent.AbandonedWorkerFailed(clock.instant(), name, cause));
        }
    }
}

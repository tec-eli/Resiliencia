package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.DeadlineScope;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import io.github.teceli.resiliencia.patterns.internal.Failures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Timeout pattern: run an operation on a virtual thread and limit how long the caller waits for it.
 * When the limit passes, the caller gets a {@link ResilientTimeoutException} at once and the thread
 * of the operation is interrupted, a real cancellation signal rather than polling. An operation that
 * ignores the interruption keeps running in the background and its result is discarded.
 *
 * <p>Since the operation runs on another thread, it does not see the {@code ThreadLocal} values of
 * the caller.
 *
 * <p>The limit always uses real time. The clock of the configuration is only used for event
 * timestamps and elapsed times.
 *
 * <p>Thread-safe: create it once and share it.
 */
public final class Timeout extends Resilient {

    private static final Logger log = LoggerFactory.getLogger(Timeout.class);

    private final String name;
    private final TimeoutConfig config;
    private final EventEmitter<TimeoutEvent> events = new EventEmitter<>(log);

    private Timeout(String name, TimeoutConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    /**
     * A Timeout with the given configuration.
     *
     * @param name identifies this instance in events. Use a fixed name, never one derived from a
     *             request or a tenant, because it is used as a metric tag.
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

    /**
     * {@inheritDoc}
     *
     * <p>In a composition of patterns, if the limit passes while the call still waits for its first
     * permit, from a bulkhead or a rate limiter, that pattern is what failed. Its rejection is thrown
     * instead of a timeout and the operation never runs. A pattern used inside the operation itself does
     * not count, because the operation is already running.
     *
     * @throws ResilientTimeoutException if the limit passes first. The operation may still be running
     */
    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        Failures.throwIfInterrupted();
        var startNanos = config.clock().nanoTime();
        var execution = new Execution<>(operation);
        var worker = Thread.ofVirtual().name(TimeoutThreadNaming.next()).start(execution);

        boolean finished;
        try {
            finished = worker.join(config.timeout());
        } catch (InterruptedException e) {
            execution.abandonByCancelledCaller();
            worker.interrupt();
            var rejection = execution.deadline.rejection();
            if (rejection.isPresent()) {
                // A deadline further out passed while the call waited for its first permit. The layers in
                // between must see a call that never ran, and not one that was too slow.
                Thread.currentThread().interrupt();
                throw rejected(rejection.get());
            }
            throw Failures.cancelledWhileWaiting("the operation to finish");
        }

        if (!finished && execution.settle()) {
            // Marked before interrupting, so the layers inside can tell an expired deadline from a
            // cancelled caller.
            var rejection = execution.deadline.expire();
            if (config.cancelOnTimeout()) {
                worker.interrupt();
            }
            if (rejection.isPresent()) {
                throw rejected(rejection.get());
            }
            events.emit(new TimeoutEvent.TimedOut(config.clock().instant(), name, config.timeout()));
            throw new ResilientTimeoutException(name, config.timeout());
        }
        return resultOf(execution, startNanos);
    }

    private RejectedException rejected(RejectedException rejection) {
        events.emit(new TimeoutEvent.Failed(config.clock().instant(), name, rejection));
        return rejection;
    }

    private <T, X extends Exception> T resultOf(Execution<T, X> execution, long startNanos) throws X {
        if (execution.failure instanceof CancelledException cancelled) {
            // The operation cancelled itself, so only its own thread has the flag set so far.
            Thread.currentThread().interrupt();
            throw cancelled;
        }
        var now = config.clock().instant();
        if (execution.error != null) {
            events.emit(new TimeoutEvent.Failed(now, name, execution.error));
            throw Failures.<RuntimeException>rethrow(execution.error);
        }
        if (execution.failure != null) {
            events.emit(new TimeoutEvent.Failed(now, name, execution.failure));
            throw Failures.<X>asDeclared(execution.failure);
        }
        var elapsed = Duration.ofNanos(config.clock().nanoTime() - startNanos);
        events.emit(new TimeoutEvent.Succeeded(now, name, elapsed));
        return execution.value;
    }

    /**
     * One run of the operation on its own thread. The result fields are written before settling and
     * read by the caller only after it, which makes them visible without further synchronization.
     */
    private final class Execution<T, X extends Exception> implements Runnable {

        private final Operation<T, X> operation;
        private final DeadlineScope deadline;
        private final AtomicBoolean settled = new AtomicBoolean();
        private T value;
        private Exception failure;
        private Throwable error; // anything that is not an Exception
        // Written before settling by the caller, and read by the worker only after failing to settle.
        private boolean callerCancelled;

        private Execution(Operation<T, X> operation) {
            this.operation = operation;
            this.deadline = DeadlineScope.create(operation);
        }

        /**
         * Claimed exactly once, by the thread of the operation when it finishes or by the caller when
         * the limit passes, so each call is reported either as on time or as abandoned.
         */
        private boolean settle() {
            return settled.compareAndSet(false, true);
        }

        /**
         * The caller leaves without a result. Whichever side settles last logs the error of the operation,
         * if any, because nobody else will ever see it.
         */
        private void abandonByCancelledCaller() {
            callerCancelled = true;
            if (!settle()) {
                logUnseenError("after its caller was cancelled");
            }
        }

        @Override
        public void run() {
            deadline.enter();
            try {
                runOperation();
            } finally {
                DeadlineScope.leave();
            }
        }

        private void runOperation() {
            try {
                value = DeadlineScope.run(operation);
            } catch (Exception e) {
                failure = Failures.isInterruption(e) && !DeadlineScope.isExpired() ? Failures.cancelled(e) : e;
            } catch (Throwable e) {
                // Rethrown on the thread of the caller, or reported as abandoned below.
                error = e;
            }
            if (settle()) {
                return;
            }
            if (callerCancelled) {
                logUnseenError("after its caller was cancelled");
            } else if (deadline.expire().isEmpty()) {
                // Expired here too, because the caller may have settled and not have marked it yet.
                reportAbandoned();
            }
        }

        private void reportAbandoned() {
            logUnseenError("after its limit had passed");
            var now = config.clock().instant();
            var thrown = error != null ? error : failure;
            events.emit(thrown == null
                    ? new TimeoutEvent.AbandonedWorkerSucceeded(now, name)
                    : new TimeoutEvent.AbandonedWorkerFailed(now, name, thrown));
        }

        private void logUnseenError(String when) {
            if (error != null) {
                // The caller already has its answer, so without this an OutOfMemoryError could go unnoticed.
                log.error("The operation of timeout '{}' failed {}", name, when, error);
            }
        }
    }
}

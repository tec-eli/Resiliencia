package io.github.teceli.resiliencia.patterns.bulkhead;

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

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Bulkhead pattern: bound how many calls may execute concurrently, isolating the protected
 * resource from overload. Built on a {@link Semaphore} — callers over the limit either fail
 * fast with {@link BulkheadFullException} (default, {@code maxWait} zero) or block for up to
 * {@code maxWait} until a permit frees up; blocking a virtual thread is cheap.
 *
 * Holds live state (the permits) and is thread-safe: create it once and share it across all
 * callers that must compete for the same permits.
 */
public final class Bulkhead implements Resilient {

    private static final Logger log = LoggerFactory.getLogger(Bulkhead.class);

    private final String name;
    private final BulkheadConfig config;
    private final EventEmitter<BulkheadEvent> events = new EventEmitter<>(log);
    private final Clock clock;
    private final Semaphore permits;

    private Bulkhead(String name, BulkheadConfig config) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.clock = config.clock();
        this.permits = new Semaphore(config.maxConcurrentCalls());
    }

    /**
     * A Bulkhead with the given configuration and all its permits free.
     *
     * @param name identifies this instance in events and rejections. Use a fixed name, never one
     *             derived from a request or a tenant, because it is used as a metric tag.
     */
    public static Bulkhead of(String name, BulkheadConfig config) {
        return new Bulkhead(name, config);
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
    public BulkheadConfig config() {
        return config;
    }

    /**
     * The events of this instance.
     */
    public EventStream<BulkheadEvent> events() {
        return events;
    }

    /**
     * How many calls hold a permit right now. Other threads can take or release permits at any
     * moment, so use it to observe the Bulkhead and not to decide whether a call will fit.
     */
    public int activeCalls() {
        return config.maxConcurrentCalls() - permits.availablePermits();
    }

    @Override
    public String patternName() {
        return "bulkhead";
    }

    @Override
    public PatternKind patternKind() {
        return PatternKind.BULKHEAD;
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
                    throw new ResilientException("Operation failed inside bulkhead", cause);
        };
    }

    @Override
    public <T> Outcome<T> outcome(Operation<T> operation) {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(maxWaitNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome.Failure<>(
                    new ResilientException("Interrupted while waiting for a bulkhead permit", e));
        }

        if (!acquired) {
            events.emit(new BulkheadEvent.Rejected(
                    clock.instant(), name, config.maxConcurrentCalls(), config.maxWait()));
            return new Outcome.Failure<>(
                    new BulkheadFullException(name, config.maxConcurrentCalls(), config.maxWait()));
        }
        try {
            events.emit(new BulkheadEvent.Permitted(clock.instant(), name, activeCalls()));
            return new Outcome.Success<>(operation.execute());
        } catch (Exception e) {
            return new Outcome.Failure<>(e);
        } finally {
            permits.release();
            events.emit(new BulkheadEvent.Finished(clock.instant(), name, activeCalls()));
        }
    }

    /** {@code maxWait} in nanoseconds, clamped to {@link Long#MAX_VALUE} instead of throwing on overflow. */
    private long maxWaitNanos() {
        try {
            return config.maxWait().toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }
}

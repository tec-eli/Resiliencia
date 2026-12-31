package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.patterns.internal.EventEmitter;
import io.github.teceli.resiliencia.patterns.internal.Failures;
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
public final class Bulkhead extends Resilient {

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

    /**
     * {@inheritDoc}
     *
     * @throws BulkheadFullException if no permit became available within the maximum wait
     */
    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        Failures.throwIfInterrupted();
        boolean acquired;
        try {
            acquired = permits.tryAcquire(maxWaitNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            throw Failures.cancelledWhileWaiting("a bulkhead permit");
        }

        if (!acquired) {
            var limit = config.maxConcurrentCalls();
            events.emit(new BulkheadEvent.Rejected(clock.instant(), name, limit, config.maxWait()));
            throw new BulkheadFullException(name, limit, config.maxWait());
        }
        try {
            events.emit(new BulkheadEvent.Permitted(clock.instant(), name, activeCalls()));
            return operation.execute();
        } catch (Exception e) {
            Failures.throwIfInterruption(e);
            throw e;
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

package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.api.RejectedException;

import java.io.Serial;
import java.time.Duration;
import java.util.Objects;

/**
 * Thrown when a Bulkhead rejects a call because all permits are in use and no permit
 * became available within the configured maximum wait time.
 *
 * <p>The {@code name} carried by this exception is the bulkhead's own name, which must be a
 * static, compile-time-known string — never request-derived or tenant-derived. It is used as a
 * cardinality-bounded key/tag in metrics and logging; unbounded distinct names would cause
 * unbounded memory growth in metrics backends.
 */
public final class BulkheadFullException extends RejectedException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int maxConcurrentCalls;
    private final Duration maxWait;

    /**
     * A rejection by a full bulkhead.
     *
     * @param name               the name of the bulkhead
     * @param maxConcurrentCalls the concurrency limit that was reached
     * @param maxWait            the configured maximum wait for a permit
     */
    public BulkheadFullException(String name, int maxConcurrentCalls, Duration maxWait) {
        this("Bulkhead '" + Objects.requireNonNull(name, "name must not be null") + "' is full: "
                + maxConcurrentCalls + " concurrent calls in flight"
                + (Objects.requireNonNull(maxWait, "maxWait must not be null").isZero()
                        ? "" : ", no permit became available (maximum wait " + maxWait + ")"),
                name, maxConcurrentCalls, maxWait);
    }

    private BulkheadFullException(String message, String name, int maxConcurrentCalls, Duration maxWait) {
        super(name, message);
        this.maxConcurrentCalls = maxConcurrentCalls;
        this.maxWait = maxWait;
    }

    /** The maximum wait did not pass, so the message must not blame it. */
    static BulkheadFullException whenTimeoutExpired(String name, int maxConcurrentCalls, Duration maxWait) {
        return new BulkheadFullException(
                "Bulkhead '" + name + "' gave the call no permit before a timeout around it expired (limit of "
                        + maxConcurrentCalls + " concurrent calls)",
                name, maxConcurrentCalls, maxWait);
    }

    /**
     * The concurrency limit that was reached.
     */
    public int maxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    /**
     * The configured maximum wait for a permit (zero means fail-fast). The call can have waited less if
     * a timeout around the bulkhead expired first.
     */
    public Duration maxWait() {
        return maxWait;
    }
}

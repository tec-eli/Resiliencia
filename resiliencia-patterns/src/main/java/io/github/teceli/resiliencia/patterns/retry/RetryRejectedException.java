package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.ResilientException;

import java.io.Serial;

/**
 * Thrown by the Retry pattern when a failure is not retryable, before the attempt budget is
 * exhausted. The rejected failure is its cause.
 */
public final class RetryRejectedException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int attemptCount;

    public RetryRejectedException(int attemptCount, Throwable cause) {
        super("Retry rejected after " + attemptCount + " attempt(s): shouldRetry declined to retry "
                + cause.getClass().getSimpleName(), cause);
        this.attemptCount = attemptCount;
    }

    /**
     * Total number of attempts made before {@code shouldRetry} declined to retry, including the
     * first call.
     */
    public int attemptCount() {
        return attemptCount;
    }
}

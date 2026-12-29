package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.RetryException;

import java.io.Serial;

/**
 * Thrown by the Retry pattern when a failure is not retryable, before the attempt budget is
 * exhausted. The rejected failure is its cause.
 */
public final class RetryRejectedException extends RetryException {

    @Serial
    private static final long serialVersionUID = 1L;

    public RetryRejectedException(int attemptCount, Throwable cause) {
        super("Retry rejected after " + attemptCount + " attempt(s): shouldRetry declined to retry "
                + cause.getClass().getSimpleName(), attemptCount, cause);
    }
}

package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.RetryException;

import java.io.Serial;

/**
 * Thrown by the Retry pattern when all configured attempts have failed.
 * Carries the total number of attempts made, with the last failure as its cause.
 */
public final class RetryExhaustedException extends RetryException {

    @Serial
    private static final long serialVersionUID = 1L;

    public RetryExhaustedException(int attemptCount, Throwable cause) {
        super("Retry exhausted after " + attemptCount + " attempt(s)", attemptCount, cause);
    }
}

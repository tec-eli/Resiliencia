package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.ResilientException;

import java.io.Serial;

/**
 * Thrown by the Retry pattern when the thread is interrupted while waiting for a backoff delay
 * between attempts. The cause is the last failure that was about to be retried, not the interrupt
 * itself. The thread's interrupt status is restored before this exception is thrown.
 */
public final class RetryInterruptedException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int attemptCount;

    public RetryInterruptedException(int attemptCount, Throwable cause) {
        super("Retry interrupted during backoff after " + attemptCount + " attempt(s)", cause);
        this.attemptCount = attemptCount;
    }

    /**
     * Total number of attempts made before the interrupt arrived, including the first call.
     */
    public int attemptCount() {
        return attemptCount;
    }
}

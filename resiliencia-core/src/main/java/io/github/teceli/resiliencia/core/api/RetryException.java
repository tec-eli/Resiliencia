
package io.github.teceli.resiliencia.core.api;

import java.io.Serial;

/**
 * Base for every failure thrown by a retry loop. Wraps the last failure of the operation, available
 * as the cause, and carries the number of attempts made.
 */
public abstract class RetryException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int attemptCount;

    protected RetryException(String message, int attemptCount, Throwable cause) {
        super(message, cause);
        this.attemptCount = attemptCount;
    }

    /**
     * Total number of attempts made before the retry loop stopped, including the first call.
     */
    public int attemptCount() {
        return attemptCount;
    }
}

package io.github.teceli.resiliencia.core.api;

import java.io.Serial;

/**
 * Thrown when the thread of a call is interrupted, whether before the call, while a pattern waits or
 * while the operation runs. The interrupt flag of the thread is left set.
 *
 * <p>The cause is the failure of the operation, or {@code null} if the operation had not failed.
 */
public final class CancelledException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    public CancelledException(String message) {
        super(message);
    }

    /**
     * @param cause the failure of the operation
     */
    public CancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}

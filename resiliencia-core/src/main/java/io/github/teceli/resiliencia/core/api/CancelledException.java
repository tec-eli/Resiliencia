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

    /**
     * A cancellation of a call whose operation had not failed.
     *
     * @param message what was interrupted
     */
    public CancelledException(String message) {
        super(message);
    }

    /**
     * A cancellation of a call whose operation failed because of the interruption.
     *
     * @param message what was interrupted
     * @param cause   the failure of the operation
     */
    public CancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}

package io.github.teceli.resiliencia.core.api;

import java.io.Serial;
import java.time.Duration;
import java.util.Objects;

/**
 * Thrown when an operation does not complete within the configured timeout.
 * The operation may still be running at that point: its thread is interrupted only if the
 * timeout is configured to cancel it, and it stops only if it responds to interruption.
 */
public final class ResilientTimeoutException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Duration timeout;

    public ResilientTimeoutException(Duration timeout) {
        super("Operation timed out after " + Objects.requireNonNull(timeout, "timeout must not be null"));
        this.timeout = timeout;
    }

    /**
     * The configured timeout that was exceeded.
     */
    public Duration timeout() {
        return timeout;
    }
}

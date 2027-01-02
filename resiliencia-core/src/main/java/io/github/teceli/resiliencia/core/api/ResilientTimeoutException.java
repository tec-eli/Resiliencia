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

    private final String name;
    private final Duration timeout;

    /**
     * An expired limit, with a message that names the instance and the limit.
     *
     * @param name    the name of the pattern instance whose limit passed
     * @param timeout the configured limit
     */
    public ResilientTimeoutException(String name, Duration timeout) {
        super("Timeout '" + Objects.requireNonNull(name, "name must not be null") + "' expired after "
                + Objects.requireNonNull(timeout, "timeout must not be null"));
        this.name = name;
        this.timeout = timeout;
    }

    /**
     * The name of the pattern instance whose limit passed, which tells apart a limit for the whole call
     * from a limit per attempt.
     */
    public String name() {
        return name;
    }

    /**
     * The configured timeout that was exceeded.
     */
    public Duration timeout() {
        return timeout;
    }
}

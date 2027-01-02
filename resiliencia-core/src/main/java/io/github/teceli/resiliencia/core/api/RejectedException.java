package io.github.teceli.resiliencia.core.api;

import java.io.Serial;
import java.util.Objects;

/**
 * Thrown when a pattern rejects a call without running the operation, for example because a
 * circuit is open or a limit was reached. Catch it to handle every rejection the same way.
 *
 * <p>A custom pattern can extend it to report its own rejections.
 */
public abstract non-sealed class RejectedException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String name;

    /**
     * A rejection by the given pattern instance.
     *
     * @param name    the name of the pattern instance that rejected the call
     * @param message why it was rejected
     */
    protected RejectedException(String name, String message) {
        super(message);
        this.name = Objects.requireNonNull(name, "name must not be null");
    }

    /**
     * The name of the pattern instance that rejected the call.
     */
    public String name() {
        return name;
    }
}

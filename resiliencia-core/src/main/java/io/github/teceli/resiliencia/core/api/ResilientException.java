package io.github.teceli.resiliencia.core.api;

import java.io.Serial;
import java.util.Objects;

/**
 * Base of every exception that the library throws because of a decision of its own: it rejected the
 * call, a deadline expired or the call was cancelled. Catching it does not cover the failures of the
 * operation, which reach the caller unchanged.
 */
public abstract sealed class ResilientException extends RuntimeException
        permits RejectedException, ResilientTimeoutException, CancelledException {

    @Serial
    private static final long serialVersionUID = 1L;

    ResilientException(String message) {
        super(Objects.requireNonNull(message, "message must not be null"));
    }

    ResilientException(String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message must not be null"),
                Objects.requireNonNull(cause, "cause must not be null"));
    }
}

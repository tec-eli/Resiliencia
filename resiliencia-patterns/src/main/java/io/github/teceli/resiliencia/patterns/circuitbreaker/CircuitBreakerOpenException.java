package io.github.teceli.resiliencia.patterns.circuitbreaker;

import io.github.teceli.resiliencia.core.api.RejectedException;

import java.io.Serial;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Thrown when a call is rejected because the circuit breaker will not let it through: either
 * the circuit is Open, or it is HalfOpen and every permitted test call has already been issued.
 * {@code openedAt} and {@code remainingWait} are only present in the Open case — a HalfOpen
 * rejection has nothing equivalent to report, since the circuit is already attempting test calls.
 *
 * <p>The {@code name} carried by this exception is the circuit breaker's own name, which must be a
 * static, compile-time-known string — never request-derived or tenant-derived. It is used as a
 * cardinality-bounded key/tag in metrics and logging; unbounded distinct names would cause
 * unbounded memory growth in metrics backends.
 */
public final class CircuitBreakerOpenException extends RejectedException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Instant openedAt;
    private final Duration remainingWait;

    private CircuitBreakerOpenException(String message, String name, Instant openedAt, Duration remainingWait) {
        super(name, message);
        this.openedAt = openedAt;
        this.remainingWait = remainingWait;
    }

    /**
     * A rejection while the circuit is Open, carrying when it opened and how much longer it
     * will stay Open before a HalfOpen test call is attempted.
     */
    public static CircuitBreakerOpenException forOpenState(String name, Instant openedAt, Duration remainingWait) {
        return new CircuitBreakerOpenException(
            "Circuit breaker '" + Objects.requireNonNull(name, "name must not be null")
                + "' is open, remaining wait "
                + Objects.requireNonNull(remainingWait, "remainingWait must not be null"),
            name, Objects.requireNonNull(openedAt, "openedAt must not be null"), remainingWait);
    }

    /**
     * A rejection while the circuit is HalfOpen, because every permitted test call has already
     * been issued.
     */
    public static CircuitBreakerOpenException forHalfOpenState(String name) {
        return new CircuitBreakerOpenException(
            "Circuit breaker '" + Objects.requireNonNull(name, "name must not be null")
                + "' is half-open with no test-call permits left",
            name, null, null);
    }

    /**
     * When the circuit opened, or empty if it was HalfOpen when it rejected the call.
     */
    public Optional<Instant> openedAt() {
        return Optional.ofNullable(openedAt);
    }

    /**
     * How long until the circuit lets a test call through, such as for an HTTP {@code Retry-After} header.
     * It is empty if the circuit was HalfOpen when it rejected the call.
     */
    public Optional<Duration> remainingWait() {
        return Optional.ofNullable(remainingWait);
    }
}

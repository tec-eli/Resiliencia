package io.github.teceli.resiliencia.patterns.ratelimiter;

import io.github.teceli.resiliencia.core.api.RejectedException;

import java.io.Serial;
import java.time.Duration;
import java.util.Objects;

/**
 * Thrown when a RateLimiter rejects a call because the current window's permits are used up
 * and no permit became available within the configured maximum wait time, or before an enclosing
 * timeout expired.
 *
 * <p>The {@code name} carried by this exception is the rate limiter's own name, which must be a
 * static, compile-time-known string — never request-derived or tenant-derived. It is used as a
 * cardinality-bounded key/tag in metrics and logging; unbounded distinct names would cause
 * unbounded memory growth in metrics backends.
 */
public final class RateLimitExceededException extends RejectedException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int limit;
    private final Duration period;
    private final Duration maxWait;
    private final Duration estimatedWait;

    /**
     * A rejection by a rate limiter without permits left.
     *
     * @param name          the name of the rate limiter
     * @param limit         the number of calls permitted per window
     * @param period        the window length
     * @param maxWait       the configured maximum wait for a permit
     * @param estimatedWait how long until the next window opens
     */
    public RateLimitExceededException(String name, int limit, Duration period, Duration maxWait,
                                      Duration estimatedWait) {
        this("Rate limiter '" + Objects.requireNonNull(name, "name must not be null") + "' exceeded: "
                + limit + " calls per " + Objects.requireNonNull(period, "period must not be null")
                + (Objects.requireNonNull(maxWait, "maxWait must not be null").isZero()
                        ? "" : ", no permit became available (maximum wait " + maxWait + ")"),
                name, limit, period, maxWait, estimatedWait);
    }

    private RateLimitExceededException(String message, String name, int limit, Duration period, Duration maxWait,
                                       Duration estimatedWait) {
        super(name, message);
        this.limit = limit;
        this.period = period;
        this.maxWait = maxWait;
        this.estimatedWait = Objects.requireNonNull(estimatedWait, "estimatedWait must not be null");
    }

    /** The maximum wait did not pass, so the message must not blame it. */
    static RateLimitExceededException whenTimeoutExpired(String name, int limit, Duration period, Duration maxWait,
                                                         Duration estimatedWait) {
        return new RateLimitExceededException(
                "Rate limiter '" + name + "' gave the call no permit before a timeout around it expired (limit of "
                        + limit + " calls per " + period + ")",
                name, limit, period, maxWait, estimatedWait);
    }

    /**
     * The number of calls permitted per window.
     */
    public int limit() {
        return limit;
    }

    /**
     * The window length.
     */
    public Duration period() {
        return period;
    }

    /**
     * How long the call was allowed to wait for a permit before being rejected
     * (zero means fail-fast). The wait can be shorter if an enclosing timeout expired first.
     */
    public Duration maxWait() {
        return maxWait;
    }

    /**
     * How long until the next window opened when the call was rejected, such as for an HTTP
     * {@code Retry-After} header. Other callers can use up that window first, so it does not guarantee
     * a permit.
     */
    public Duration estimatedWait() {
        return estimatedWait;
    }
}

package io.github.teceli.resiliencia.core.api;

/**
 * The kind of a resilience pattern, used for internal identity checks — e.g. Policy order
 * validation — without coupling to concrete pattern types.
 *
 * <p>This is not an observability concept: human-readable identification (events, metrics, logs)
 * uses {@link Resilient#patternName()} instead.
 *
 * <p>A later version can add new kinds, so a {@code switch} over them needs a {@code default} branch to
 * keep compiling.
 */
public enum PatternKind {
    /**
     * Runs the operation again when it fails.
     */
    RETRY,
    /**
     * Limits how long the caller waits.
     */
    TIMEOUT,
    /**
     * Stops calling a service that is failing or slow.
     */
    CIRCUIT_BREAKER,
    /**
     * Limits how many calls run at the same time.
     */
    BULKHEAD,
    /**
     * Limits how many calls start in each period.
     */
    RATE_LIMITER,
    /**
     * A user-defined {@link Resilient} implementation that is none of the built-in patterns.
     * Order validation makes no assumptions about custom patterns.
     */
    CUSTOM
}

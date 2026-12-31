package io.github.teceli.resiliencia.metrics;

import io.github.teceli.resiliencia.compose.Policy;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadEvent;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerEvent;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterEvent;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryEvent;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;

/**
 * Reports what the patterns do as metrics. Bind each pattern instance once, right after creating it:
 *
 * <pre>{@code
 * var metrics = new ResilienceMetrics(sink);
 * metrics.bind(circuitBreaker);
 * }</pre>
 *
 * <p>Counters and timers come from the events of the pattern, on the thread of the call. Gauges read
 * the pattern itself whenever the backend asks, so they exist from the start and are never stale.
 *
 * <p>Binding the same instance twice counts everything twice, and there is no way to unbind it.
 *
 * <p>Every metric of a pattern has a {@code name} tag with the name of the instance. Use a fixed set
 * of names, never one derived from a request or a tenant: each new name creates new metrics, which
 * can exhaust the memory of the backend. As a last resort, new combinations of metric and tags are
 * dropped once there are 10,000 of them, and the ones already in use keep working.
 *
 * <p>A backend that fails is logged and never affects a call.
 */
public final class ResilienceMetrics {

    private static final Logger log = LoggerFactory.getLogger(ResilienceMetrics.class);

    static final int MAX_SERIES = 10_000;

    private static final String CAUSE_OTHER = "other";
    private static final String TAG_NAME = "name";
    private static final String TAG_CAUSE = "cause";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_TO = "to";
    private static final String PERMITTED = "PERMITTED";
    private static final String REJECTED = "REJECTED";

    private final MetricSink sink;
    private final Set<Class<? extends Throwable>> causeAllowlist;
    private final Set<Series> knownSeries = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean limitLogged = new AtomicBoolean();

    /**
     * Metrics without a {@code cause} tag.
     *
     * @param sink where to record them
     */
    public ResilienceMetrics(MetricSink sink) {
        this(sink, Set.of());
    }

    /**
     * Metrics whose failures have a {@code cause} tag. Its value is the full name of the most specific
     * class in the list that matches the exception, such as {@code java.io.IOException}, or {@code other}
     * if none does, so there are never more values than classes in the list plus one. An empty list
     * disables the tag.
     *
     * @param sink           where to record them
     * @param causeAllowlist the exception types to tell apart
     */
    public ResilienceMetrics(MetricSink sink, Set<Class<? extends Throwable>> causeAllowlist) {
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.causeAllowlist = Set.copyOf(Objects.requireNonNull(causeAllowlist, "causeAllowlist must not be null"));
    }

    public void bind(Retry retry) {
        Objects.requireNonNull(retry, "retry must not be null");
        retry.events().subscribe(this::onRetryEvent);
    }

    public void bind(Timeout timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        timeout.events().subscribe(this::onTimeoutEvent);
    }

    public void bind(CircuitBreaker circuitBreaker) {
        Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        var tags = Map.of(TAG_NAME, circuitBreaker.name());
        gauge("resilience.circuitbreaker.state", tags, () -> stateValue(circuitBreaker.state()));
        gauge("resilience.circuitbreaker.failure_rate", tags, circuitBreaker::failureRate);
        circuitBreaker.events().subscribe(this::onCircuitBreakerEvent);
    }

    public void bind(Bulkhead bulkhead) {
        Objects.requireNonNull(bulkhead, "bulkhead must not be null");
        gauge("resilience.bulkhead.active_calls", Map.of(TAG_NAME, bulkhead.name()), bulkhead::activeCalls);
        bulkhead.events().subscribe(this::onBulkheadEvent);
    }

    public void bind(RateLimiter rateLimiter) {
        Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        gauge("resilience.ratelimiter.remaining_permits", Map.of(TAG_NAME, rateLimiter.name()),
                rateLimiter::remainingPermits);
        rateLimiter.events().subscribe(this::onRateLimiterEvent);
    }

    /**
     * Counts the warnings found when the Policy was built. It does not bind the patterns inside it,
     * because a pattern shared by several policies would be counted more than once.
     */
    public void bind(Policy policy) {
        Objects.requireNonNull(policy, "policy must not be null");
        for (var warning : policy.warnings()) {
            count("resilience.policy.validation_warnings",
                    Map.of("outer", warning.outer().name(), "inner", warning.inner().name()));
        }
    }

    private void onRetryEvent(RetryEvent event) {
        switch (event) {
            case RetryEvent.AttemptFailed e ->
                    count("resilience.retry.attempts", tagsWithCause(e.name(), e.failure()));
            case RetryEvent.Succeeded e ->
                    count("resilience.retry.success", Map.of(TAG_NAME, e.name()));
            case RetryEvent.Exhausted e ->
                    count("resilience.retry.exhausted", tagsWithCause(e.name(), e.failure()));
            case RetryEvent.Rejected e ->
                    count("resilience.retry.rejected", tagsWithCause(e.name(), e.failure()));
            case RetryEvent.Interrupted e ->
                    count("resilience.retry.interrupted", tagsWithCause(e.name(), e.failure()));
            default -> { /* an event without a metric */ }
        }
    }

    private void onTimeoutEvent(TimeoutEvent event) {
        switch (event) {
            case TimeoutEvent.Succeeded e ->
                    time("resilience.timeout.duration", Map.of(TAG_NAME, e.name()), e.elapsed());
            case TimeoutEvent.Failed e ->
                    count("resilience.timeout.failed", tagsWithCause(e.name(), e.failure()));
            case TimeoutEvent.TimedOut e ->
                    count("resilience.timeout.timed_out", Map.of(TAG_NAME, e.name()));
            case TimeoutEvent.AbandonedWorkerSucceeded e ->
                    count("resilience.timeout.abandoned", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, "SUCCEEDED"));
            case TimeoutEvent.AbandonedWorkerFailed e ->
                    count("resilience.timeout.abandoned", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, "FAILED"));
            default -> { /* an event without a metric */ }
        }
    }

    private void onCircuitBreakerEvent(CircuitBreakerEvent event) {
        var transitions = "resilience.circuitbreaker.transitions";
        switch (event) {
            case CircuitBreakerEvent.Opened e ->
                    count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "OPEN", "reason", e.reason().name()));
            case CircuitBreakerEvent.HalfOpened e ->
                    count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "HALF_OPEN"));
            case CircuitBreakerEvent.Closed e -> {
                count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "CLOSED"));
                count("resilience.circuitbreaker.closed_test_calls", Map.of(TAG_NAME, e.name()),
                        e.successfulTestCalls());
            }
            case CircuitBreakerEvent.CallRecorded e ->
                    time("resilience.circuitbreaker.calls",
                            Map.of(TAG_NAME, e.name(), "successful", String.valueOf(e.successful())), e.elapsed());
            case CircuitBreakerEvent.Rejected e ->
                    count("resilience.circuitbreaker.rejected",
                            Map.of(TAG_NAME, e.name(), "phase", e.phase().name()));
            default -> { /* an event without a metric */ }
        }
    }

    private void onBulkheadEvent(BulkheadEvent event) {
        switch (event) {
            case BulkheadEvent.Permitted e ->
                    count("resilience.bulkhead.calls", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, PERMITTED));
            case BulkheadEvent.Rejected e ->
                    count("resilience.bulkhead.calls", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, REJECTED));
            default -> { /* an event without a metric */ }
        }
    }

    private void onRateLimiterEvent(RateLimiterEvent event) {
        switch (event) {
            case RateLimiterEvent.Permitted e ->
                    count("resilience.ratelimiter.calls", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, PERMITTED));
            case RateLimiterEvent.Rejected e ->
                    count("resilience.ratelimiter.calls", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, REJECTED));
            default -> { /* an event without a metric */ }
        }
    }

    private static double stateValue(CircuitState state) {
        return switch (state) {
            case CircuitState.Closed closed -> 0;
            case CircuitState.Open open -> 1;
            case CircuitState.HalfOpen halfOpen -> 2;
        };
    }

    private Map<String, String> tagsWithCause(String name, Throwable failure) {
        return causeAllowlist.isEmpty()
                ? Map.of(TAG_NAME, name)
                : Map.of(TAG_NAME, name, TAG_CAUSE, causeOf(failure));
    }

    /**
     * The most specific class in the allowlist that matches, and never the class of the exception
     * itself, which would leave the number of values unbounded.
     */
    private String causeOf(Throwable failure) {
        Class<? extends Throwable> mostSpecific = null;
        for (var candidate : causeAllowlist) {
            if (candidate.isInstance(failure)
                    && (mostSpecific == null || mostSpecific.isAssignableFrom(candidate))) {
                mostSpecific = candidate;
            }
        }
        return mostSpecific != null ? mostSpecific.getName() : CAUSE_OTHER;
    }

    private void count(String metric, Map<String, String> tags) {
        count(metric, tags, 1);
    }

    private void count(String metric, Map<String, String> tags, long amount) {
        record(metric, tags, () -> sink.count(metric, tags, amount));
    }

    private void time(String metric, Map<String, String> tags, Duration elapsed) {
        record(metric, tags, () -> sink.time(metric, tags, elapsed));
    }

    private void gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        record(metric, tags, () -> sink.gauge(metric, tags, value));
    }

    /**
     * Isolates each call to the sink, so when one event feeds two metrics the second one is recorded
     * even if the first one fails.
     */
    private void record(String metric, Map<String, String> tags, Runnable recording) {
        if (!isWithinLimit(new Series(metric, tags))) {
            return;
        }
        try {
            recording.run();
        } catch (Exception e) {
            log.warn("Could not record the metric {}", metric, e);
        }
    }

    /**
     * Whether a series can be recorded: always if it is already known, and otherwise only while there is
     * room for it. The limit is approximate when several threads add series at once, which avoids a lock.
     */
    private boolean isWithinLimit(Series series) {
        if (knownSeries.contains(series)) {
            return true;
        }
        if (knownSeries.size() >= MAX_SERIES) {
            if (limitLogged.compareAndSet(false, true)) {
                log.warn("There are already {} combinations of metric and tags, so new ones are dropped. This "
                        + "usually means that pattern names are not static.", MAX_SERIES);
            }
            return false;
        }
        knownSeries.add(series);
        return true;
    }

    /** A metric with one set of tags, which is what a backend keeps in memory. */
    private record Series(String metric, Map<String, String> tags) {
    }
}

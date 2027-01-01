package io.github.teceli.resiliencia.metrics;

import io.github.teceli.resiliencia.compose.Policy;
import io.github.teceli.resiliencia.core.spi.Subscription;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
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
 * <p>Binding the same instance twice counts everything twice. If a pattern is replaced or no longer
 * used, close what {@code bind} returned: the backend stops reading it, so it can be garbage collected.
 * What was already counted is kept.
 *
 * <p>Two instances of the same kind with the same name share their counters, and the gauges show the one
 * bound last.
 *
 * <p>Every metric of a pattern has a {@code name} tag with the name of the instance. Use a fixed set
 * of names, never one derived from a request or a tenant: each new name creates new metrics, which
 * can exhaust the memory of the backend. As a last resort, new combinations of metric and tags are
 * dropped once there are 10,000 of them, and the ones already in use keep working.
 *
 * <p>A backend that fails is logged and never affects a call, also if it is a version of the library that
 * lacks a class or a method. Any other {@link Error}, such as running out of memory, is not hidden.
 */
public final class ResilienceMetrics {

    private static final Logger log = LoggerFactory.getLogger(ResilienceMetrics.class);

    static final int MAX_SERIES = 10_000;

    private static final String CAUSE_OTHER = "other";
    private static final String TAG_NAME = "name";
    private static final String TAG_CAUSE = "cause";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_TO = "to";
    private static final String TAG_REASON = "reason";
    private static final String NO_REASON = "NONE";
    private static final String PERMITTED = "PERMITTED";
    private static final String REJECTED = "REJECTED";
    private static final String SUCCEEDED = "SUCCEEDED";
    private static final String FAILED = "FAILED";

    private final MetricSink sink;
    private final Set<Class<? extends Throwable>> causeAllowlist;
    private final Set<Series> knownSeries = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean limitLogged = new AtomicBoolean();
    private final Lock gaugesLock = new ReentrantLock();
    private final Map<Series, SharedGauge> gauges = new HashMap<>(); // guarded by gaugesLock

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

    /**
     * Reports the attempts and the final result of each call.
     *
     * @return closing it stops recording the metrics of this pattern
     */
    public Subscription bind(Retry retry) {
        Objects.requireNonNull(retry, "retry must not be null");
        return retry.events().subscribe(this::onRetryEvent);
    }

    /**
     * Reports how long the calls take, and the ones that fail or time out.
     *
     * @return closing it stops recording the metrics of this pattern
     */
    public Subscription bind(Timeout timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        return timeout.events().subscribe(this::onTimeoutEvent);
    }

    /**
     * Reports the state, the failure rate, the calls and the transitions.
     *
     * @return closing it stops recording the metrics of this pattern and removes its gauges
     */
    public Subscription bind(CircuitBreaker circuitBreaker) {
        Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        var tags = Map.of(TAG_NAME, circuitBreaker.name());
        return closingAll(
                gauge("resilience.circuitbreaker.state", tags, () -> stateValue(circuitBreaker.state())),
                gauge("resilience.circuitbreaker.failure_rate", tags, circuitBreaker::failureRate),
                circuitBreaker.events().subscribe(this::onCircuitBreakerEvent));
    }

    /**
     * Reports the active calls, and the ones let through or rejected.
     *
     * @return closing it stops recording the metrics of this pattern and removes its gauge
     */
    public Subscription bind(Bulkhead bulkhead) {
        Objects.requireNonNull(bulkhead, "bulkhead must not be null");
        return closingAll(
                gauge("resilience.bulkhead.active_calls", Map.of(TAG_NAME, bulkhead.name()), bulkhead::activeCalls),
                bulkhead.events().subscribe(this::onBulkheadEvent));
    }

    /**
     * Reports the permits left, and the calls let through or rejected.
     *
     * @return closing it stops recording the metrics of this pattern and removes its gauge
     */
    public Subscription bind(RateLimiter rateLimiter) {
        Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        return closingAll(
                gauge("resilience.ratelimiter.remaining_permits", Map.of(TAG_NAME, rateLimiter.name()),
                        rateLimiter::remainingPermits),
                rateLimiter.events().subscribe(this::onRateLimiterEvent));
    }

    /**
     * Counts the warnings found when the Policy was built. It does not bind the patterns inside it,
     * because a pattern shared by several policies would be counted more than once.
     *
     * @return closing it has no effect, because the warnings are counted only once, here
     */
    public Subscription bind(Policy policy) {
        Objects.requireNonNull(policy, "policy must not be null");
        for (var warning : policy.warnings()) {
            count("resilience.policy.validation_warnings",
                    Map.of("outer", warning.outer().name(), "inner", warning.inner().name()));
        }
        return closingAll();
    }

    private void onRetryEvent(RetryEvent event) {
        switch (event) {
            case RetryEvent.AttemptFailed e ->
                    count("resilience.retry.failed_attempts", tagsWithCause(e.name(), e.failure()));
            case RetryEvent.Succeeded e ->
                    count("resilience.retry.succeeded", Map.of(TAG_NAME, e.name()));
            case RetryEvent.Exhausted e ->
                    count("resilience.retry.exhausted", tagsWithCause(e.name(), e.failure()));
            case RetryEvent.NotRetryable e ->
                    count("resilience.retry.not_retryable", tagsWithCause(e.name(), e.failure()));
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
                    count("resilience.timeout.abandoned", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, SUCCEEDED));
            case TimeoutEvent.AbandonedWorkerFailed e ->
                    count("resilience.timeout.abandoned", Map.of(TAG_NAME, e.name(), TAG_OUTCOME, FAILED));
            default -> { /* an event without a metric */ }
        }
    }

    /**
     * Every transition has the same tags, even those without a reason: Prometheus drops a series whose tags
     * are not the ones of the first series with that name.
     */
    private void onCircuitBreakerEvent(CircuitBreakerEvent event) {
        var transitions = "resilience.circuitbreaker.transitions";
        switch (event) {
            case CircuitBreakerEvent.Opened e ->
                    count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "OPEN", TAG_REASON, e.reason().name()));
            case CircuitBreakerEvent.HalfOpened e ->
                    count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "HALF_OPEN", TAG_REASON, NO_REASON));
            case CircuitBreakerEvent.Closed e -> {
                count(transitions, Map.of(TAG_NAME, e.name(), TAG_TO, "CLOSED", TAG_REASON, NO_REASON));
                count("resilience.circuitbreaker.closed_test_calls", Map.of(TAG_NAME, e.name()),
                        e.successfulTestCalls());
            }
            case CircuitBreakerEvent.CallRecorded e ->
                    time("resilience.circuitbreaker.calls",
                            Map.of(TAG_NAME, e.name(), TAG_OUTCOME, e.successful() ? SUCCEEDED : FAILED), e.elapsed());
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
        recordSafely(metric, tags, () -> sink.count(metric, tags, amount));
    }

    private void time(String metric, Map<String, String> tags, Duration elapsed) {
        recordSafely(metric, tags, () -> sink.time(metric, tags, elapsed));
    }

    /**
     * Reads the gauge from this value from now on. The sink sees a single gauge for each series, whatever
     * the number of instances with the same name, so replacing one never leaves the old one behind.
     */
    private Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        var series = new Series(metric, tags);
        var reading = new Reading(value);
        gaugesLock.lock();
        try {
            var gauge = gauges.get(series);
            if (gauge == null) {
                gauge = new SharedGauge(reading);
                if (!register(series, gauge)) {
                    return closingAll();
                }
                gauges.put(series, gauge);
            } else {
                gauge.add(reading);
            }
            var registered = gauge;
            return () -> removeReading(series, registered, reading);
        } finally {
            gaugesLock.unlock();
        }
    }

    private boolean register(Series series, SharedGauge gauge) {
        if (!isWithinLimit(series)) {
            return false;
        }
        try {
            gauge.registration = sink.gauge(series.metric(), series.tags(), gauge);
            return true;
        } catch (Exception | LinkageError e) {
            log.warn("Could not register the gauge {}", series.metric(), e);
            return false;
        }
    }

    /** Goes back to the previous instance with the same name, or removes the gauge if there is none. */
    private void removeReading(Series series, SharedGauge gauge, Reading reading) {
        gaugesLock.lock();
        try {
            if (!gauge.remove(reading) || gauge.hasReadings()) {
                return;
            }
            gauges.remove(series);
            knownSeries.remove(series);
            gauge.registration.close();
        } catch (Exception | LinkageError e) {
            log.warn("Could not remove the gauge {}", series.metric(), e);
        } finally {
            gaugesLock.unlock();
        }
    }

    private static Subscription closingAll(Subscription... subscriptions) {
        return () -> {
            for (var subscription : subscriptions) {
                subscription.close();
            }
        };
    }

    /**
     * Isolates each call to the sink, so when one event feeds two metrics the second one is recorded
     * even if the first one fails.
     */
    private void recordSafely(String metric, Map<String, String> tags, Runnable recording) {
        if (!isWithinLimit(new Series(metric, tags))) {
            return;
        }
        try {
            recording.run();
        } catch (Exception | LinkageError e) {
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

    /** The value of one instance. Not a record: equality by identity keeps two instances apart. */
    private static final class Reading {

        private final DoubleSupplier value;

        private Reading(DoubleSupplier value) {
            this.value = value;
        }
    }

    /** What the sink reads: the value of the instance bound last. Only reading it is safe without the lock. */
    private static final class SharedGauge implements DoubleSupplier {

        private final List<Reading> readings = new ArrayList<>();
        private final AtomicReference<Reading> latest = new AtomicReference<>();
        private Subscription registration;

        private SharedGauge(Reading first) {
            add(first);
        }

        private void add(Reading reading) {
            readings.add(reading);
            latest.set(reading);
        }

        private boolean remove(Reading reading) {
            var removed = readings.remove(reading);
            if (!readings.isEmpty()) {
                latest.set(readings.getLast());
            }
            return removed;
        }

        private boolean hasReadings() {
            return !readings.isEmpty();
        }

        @Override
        public double getAsDouble() {
            return latest.get().value.getAsDouble();
        }
    }
}

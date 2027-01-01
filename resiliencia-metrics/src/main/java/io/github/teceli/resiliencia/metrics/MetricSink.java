package io.github.teceli.resiliencia.metrics;

import io.github.teceli.resiliencia.core.spi.Subscription;

import java.time.Duration;
import java.util.Map;
import java.util.function.DoubleSupplier;

/**
 * Where metrics are recorded, for example a Micrometer registry. An implementation knows nothing
 * about resilience patterns: it receives names, tags and values.
 *
 * <p>{@link #count} and {@link #time} run during every protected call. They must not block, so no I/O
 * and no lock that could wait, and they should allocate little. An exception they throw is logged and
 * never affects the call.
 *
 * <p>Tag maps are immutable and can be kept.
 */
public interface MetricSink {

    /**
     * Add to a counter.
     *
     * @param amount how much to add, never negative
     */
    void count(String metric, Map<String, String> tags, long amount);

    /**
     * Record how long something took.
     */
    void time(String metric, Map<String, String> tags, Duration elapsed);

    /**
     * Register a gauge. The value must be read each time the metric is reported, and not stored. One
     * {@code ResilienceMetrics} does not register the same metric and tags again until the previous gauge is
     * closed, but two of them that share a backend can.
     *
     * @param value reads the current value. It can be called from any thread
     * @return closing it removes this gauge and no other one, so the value is no longer reported and can be
     *         garbage collected
     */
    Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value);
}

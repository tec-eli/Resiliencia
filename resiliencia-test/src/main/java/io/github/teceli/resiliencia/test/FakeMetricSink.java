package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.core.spi.Subscription;
import io.github.teceli.resiliencia.metrics.MetricSink;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleSupplier;

/**
 * A {@link MetricSink} that keeps everything in memory, to assert which metrics were recorded. Metrics
 * are looked up by name and by their exact set of tags. Thread-safe.
 */
public final class FakeMetricSink implements MetricSink {

    private final Map<MetricId, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<MetricId, List<Duration>> timers = new ConcurrentHashMap<>();
    private final Map<MetricId, DoubleSupplier> gauges = new ConcurrentHashMap<>();

    @Override
    public void count(String metric, Map<String, String> tags, long amount) {
        counters.computeIfAbsent(new MetricId(metric, tags), id -> new LongAdder()).add(amount);
    }

    @Override
    public void time(String metric, Map<String, String> tags, Duration elapsed) {
        timers.computeIfAbsent(new MetricId(metric, tags), id -> new CopyOnWriteArrayList<>()).add(elapsed);
    }

    @Override
    public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        var id = new MetricId(metric, tags);
        gauges.put(id, value);
        return () -> gauges.remove(id, value);
    }

    /**
     * The total of a counter, or 0 if nothing was counted.
     */
    public long counter(String metric, Map<String, String> tags) {
        var counter = counters.get(new MetricId(metric, tags));
        return counter != null ? counter.sum() : 0;
    }

    /**
     * The durations recorded by a timer, in order, or an empty list if there are none.
     */
    public List<Duration> timer(String metric, Map<String, String> tags) {
        return List.copyOf(timers.getOrDefault(new MetricId(metric, tags), List.of()));
    }

    /**
     * The value of a gauge right now, or empty if it is not registered.
     */
    public OptionalDouble gauge(String metric, Map<String, String> tags) {
        var value = gauges.get(new MetricId(metric, tags));
        return value != null ? OptionalDouble.of(value.getAsDouble()) : OptionalDouble.empty();
    }

    private record MetricId(String metric, Map<String, String> tags) {
        private MetricId {
            Objects.requireNonNull(metric, "metric must not be null");
            tags = Map.copyOf(tags);
        }
    }
}

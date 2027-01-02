package io.github.teceli.resiliencia.metrics;

import io.github.teceli.resiliencia.core.spi.Subscription;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleSupplier;

class RecordingSink implements MetricSink {

    private final Map<Id, Long> counters = new ConcurrentHashMap<>();
    private final Map<Id, List<Duration>> timers = new ConcurrentHashMap<>();
    private final Map<Id, DoubleSupplier> gauges = new ConcurrentHashMap<>();

    @Override
    public void count(String metric, Map<String, String> tags, long amount) {
        counters.merge(new Id(metric, tags), amount, Long::sum);
    }

    @Override
    public void time(String metric, Map<String, String> tags, Duration elapsed) {
        timers.computeIfAbsent(new Id(metric, tags), id -> new CopyOnWriteArrayList<>()).add(elapsed);
    }

    @Override
    public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        var id = new Id(metric, tags);
        if (gauges.putIfAbsent(id, value) != null) {
            throw new IllegalStateException("registered twice: " + id);
        }
        return () -> gauges.remove(id);
    }

    long counter(String metric, String... tags) {
        return counters.getOrDefault(Id.of(metric, tags), 0L);
    }

    List<Duration> timer(String metric, String... tags) {
        return timers.getOrDefault(Id.of(metric, tags), List.of());
    }

    double gauge(String metric, String... tags) {
        return gauges.get(Id.of(metric, tags)).getAsDouble();
    }

    int counterCount() {
        return counters.size();
    }

    int gaugeCount() {
        return gauges.size();
    }

    private record Id(String metric, Map<String, String> tags) {

        private static Id of(String metric, String... tags) {
            var map = new HashMap<String, String>();
            for (int i = 0; i < tags.length; i += 2) {
                map.put(tags[i], tags[i + 1]);
            }
            return new Id(metric, Map.copyOf(map));
        }
    }
}

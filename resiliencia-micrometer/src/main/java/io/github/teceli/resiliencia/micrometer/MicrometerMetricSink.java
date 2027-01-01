package io.github.teceli.resiliencia.micrometer;

import io.github.teceli.resiliencia.core.spi.Subscription;
import io.github.teceli.resiliencia.metrics.MetricSink;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;

/**
 * Records metrics in a Micrometer {@link MeterRegistry}.
 *
 * <p>Its timers never enable percentile histograms or service level objectives, because Micrometer
 * then takes a lock that can pin a virtual thread. An application that needs them can enable them
 * with a {@code MeterFilter}.
 */
public final class MicrometerMetricSink implements MetricSink {

    private final MeterRegistry registry;

    /**
     * Records in the given registry.
     */
    public MicrometerMetricSink(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    @Override
    public void count(String metric, Map<String, String> tags, long amount) {
        registry.counter(metric, tagsOf(tags)).increment((double) amount);
    }

    @Override
    public void time(String metric, Map<String, String> tags, Duration elapsed) {
        registry.timer(metric, tagsOf(tags)).record(elapsed);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The registry keeps a strong reference to what the gauge reads until it is closed. If it already
     * has a gauge with the same name and tags, it keeps that one, and closing this one does not remove it.
     */
    @Override
    public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        var existing = registry.getMeters();
        var gauge = Gauge.builder(metric, value::getAsDouble).tags(tagsOf(tags)).register(registry);
        // The registry returns the gauge it already had, which belongs to another sink or to the application.
        if (existing.stream().anyMatch(meter -> meter == gauge)) {
            return () -> { };
        }
        // A second close must not remove a newer gauge with the same name and tags.
        var removed = new AtomicBoolean();
        return () -> {
            if (removed.compareAndSet(false, true)) {
                registry.remove(gauge);
            }
        };
    }

    /** Not a {@code Tags}: the methods of the registry that take one do not exist before Micrometer 1.16. */
    private static Iterable<Tag> tagsOf(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Tag.of(tag.getKey(), tag.getValue())).toList();
    }
}

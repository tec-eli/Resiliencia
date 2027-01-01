package io.github.teceli.resiliencia.opentelemetry;

import io.github.teceli.resiliencia.core.spi.Subscription;
import io.github.teceli.resiliencia.metrics.MetricSink;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleSupplier;

/**
 * Records metrics with an OpenTelemetry {@link Meter}. Durations are in milliseconds, and how they are
 * recorded depends on the {@link DurationInstrumentationMode}.
 */
public final class OpenTelemetryMetricSink implements MetricSink {

    private static final String MILLISECONDS = "ms";

    private final Meter meter;
    private final DurationInstrumentationMode durationMode;

    private final Map<String, LongCounter> counters = new ConcurrentHashMap<>();
    private final Map<String, DoubleCounter> durationSums = new ConcurrentHashMap<>();
    private final Map<String, DoubleHistogram> histograms = new ConcurrentHashMap<>();
    private final Map<String, List<GaugeReading>> gauges = new ConcurrentHashMap<>();

    /**
     * Records durations in {@link DurationInstrumentationMode#SAFE} mode.
     */
    public OpenTelemetryMetricSink(Meter meter) {
        this(meter, DurationInstrumentationMode.SAFE);
    }

    public OpenTelemetryMetricSink(Meter meter, DurationInstrumentationMode durationMode) {
        this.meter = Objects.requireNonNull(meter, "meter must not be null");
        this.durationMode = Objects.requireNonNull(durationMode, "durationMode must not be null");
    }

    @Override
    public void count(String metric, Map<String, String> tags, long amount) {
        counter(metric).add(amount, attributesOf(tags));
    }

    @Override
    public void time(String metric, Map<String, String> tags, Duration elapsed) {
        var attributes = attributesOf(tags);
        var millis = elapsed.toNanos() / 1_000_000.0;
        switch (durationMode) {
            case SAFE -> {
                counter(metric + ".count").add(1, attributes);
                durationSum(metric + ".sum").add(millis, attributes);
            }
            case DETAILED -> histogram(metric).record(millis, attributes);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>All the gauges with the same name share one instrument, which reports a value for each set of
     * tags.
     */
    @Override
    public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
        var readings = gauges.computeIfAbsent(metric, this::registerGauge);
        var reading = new GaugeReading(attributesOf(tags), value);
        readings.add(reading);
        return () -> readings.remove(reading);
    }

    private List<GaugeReading> registerGauge(String metric) {
        var readings = new CopyOnWriteArrayList<GaugeReading>();
        meter.gaugeBuilder(metric).buildWithCallback(measurement -> readings.forEach(
                reading -> measurement.record(reading.value().getAsDouble(), reading.attributes())));
        return readings;
    }

    private LongCounter counter(String name) {
        return counters.computeIfAbsent(name, key -> meter.counterBuilder(key).build());
    }

    private DoubleCounter durationSum(String name) {
        return durationSums.computeIfAbsent(name,
                key -> meter.counterBuilder(key).ofDoubles().setUnit(MILLISECONDS).build());
    }

    private DoubleHistogram histogram(String name) {
        return histograms.computeIfAbsent(name,
                key -> meter.histogramBuilder(key).setUnit(MILLISECONDS).build());
    }

    private static Attributes attributesOf(Map<String, String> tags) {
        var attributes = Attributes.builder();
        tags.forEach(attributes::put);
        return attributes.build();
    }

    private record GaugeReading(Attributes attributes, DoubleSupplier value) {
    }
}

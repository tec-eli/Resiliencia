package io.github.teceli.resiliencia.opentelemetry;

import io.github.teceli.resiliencia.metrics.ResilienceMetrics;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.tuple;

class OpenTelemetryMetricSinkTest {

    private static final AttributeKey<String> NAME = AttributeKey.stringKey("name");
    private static final Map<String, String> TAGS = Map.of("name", "orders");

    private final InMemoryMetricReader reader = InMemoryMetricReader.create();
    private final Meter meter = SdkMeterProvider.builder().registerMetricReader(reader).build().get("test");
    private final OpenTelemetryMetricSink sink = new OpenTelemetryMetricSink(meter);

    @Test
    void should_addTheAmount_when_counting() {
        sink.count("calls", TAGS, 1);
        sink.count("calls", TAGS, 4);

        assertThat(exported("calls").getLongSumData().getPoints()).singleElement().satisfies(point -> {
            assertThat(point.getValue()).isEqualTo(5);
            assertThat(point.getAttributes()).isEqualTo(Attributes.of(NAME, "orders"));
        });
    }

    @Test
    void should_recordCountAndSum_when_timingInSafeMode() {
        sink.time("duration", TAGS, Duration.ofNanos(1_500_000));
        sink.time("duration", TAGS, Duration.ofMillis(2));

        assertThat(exported("duration.count").getLongSumData().getPoints()).singleElement()
                .satisfies(point -> assertThat(point.getValue()).isEqualTo(2));
        assertThat(exported("duration.sum").getDoubleSumData().getPoints()).singleElement()
                .satisfies(point -> assertThat(point.getValue()).isEqualTo(0.0035));
        assertThat(exported("duration.sum").getUnit()).isEqualTo("s");
        assertThat(reader.collectAllMetrics()).extracting(MetricData::getName).doesNotContain("duration");
    }

    @Test
    void should_recordAHistogram_when_timingInDetailedMode() {
        var detailed = new OpenTelemetryMetricSink(meter, DurationInstrumentationMode.DETAILED);

        detailed.time("duration", TAGS, Duration.ofMillis(150));

        assertThat(exported("duration").getHistogramData().getPoints()).singleElement().satisfies(point -> {
            assertThat(point.getCount()).isEqualTo(1);
            assertThat(point.getSum()).isEqualTo(0.15);
            assertThat(point.getBoundaries()).startsWith(0.005).endsWith(10.0);
        });
        assertThat(exported("duration").getUnit()).isEqualTo("s");
    }

    @Test
    void should_readTheCurrentValueOfEachInstance_when_gaugesShareTheName() {
        var orders = new AtomicInteger(1);
        sink.gauge("active", TAGS, orders::get);
        sink.gauge("active", Map.of("name", "payments"), () -> 5);

        orders.set(3);

        assertThat(exported("active").getDoubleGaugeData().getPoints())
                .extracting(point -> point.getAttributes().get(NAME), DoublePointData::getValue)
                .containsExactlyInAnyOrder(
                        tuple("orders", 3.0),
                        tuple("payments", 5.0));
    }

    @Test
    void should_stopReportingOnlyThatInstance_when_gaugeIsClosed() {
        var orders = sink.gauge("active", TAGS, () -> 1);
        sink.gauge("active", Map.of("name", "payments"), () -> 5);

        orders.close();

        assertThat(exported("active").getDoubleGaugeData().getPoints()).singleElement()
                .satisfies(point -> assertThat(point.getAttributes().get(NAME)).isEqualTo("payments"));
    }

    @Test
    void should_reportTheOtherInstances_when_oneGaugeFails() {
        sink.gauge("active", TAGS, () -> {
            throw new IllegalStateException("boom");
        });
        sink.gauge("active", Map.of("name", "payments"), () -> 5);

        assertThat(exported("active").getDoubleGaugeData().getPoints()).singleElement()
                .satisfies(point -> assertThat(point.getAttributes().get(NAME)).isEqualTo("payments"));
    }

    @Test
    void should_exportThePatternMetrics_when_patternIsBound() {
        var circuitBreaker = CircuitBreaker.of("orders");
        new ResilienceMetrics(sink).bind(circuitBreaker);

        circuitBreaker.call(() -> "done");

        assertThat(exported("resilience.circuitbreaker.state").getDoubleGaugeData().getPoints()).singleElement()
                .satisfies(point -> assertThat(point.getValue()).isZero());
        assertThat(exported("resilience.circuitbreaker.calls.count").getLongSumData().getPoints()).hasSize(1);
    }

    @Test
    void should_throwNullPointerException_when_argumentIsNull() {
        assertThatNullPointerException().isThrownBy(() -> new OpenTelemetryMetricSink(null));
        assertThatNullPointerException().isThrownBy(() -> new OpenTelemetryMetricSink(meter, null));
    }

    private MetricData exported(String name) {
        return reader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("not exported: " + name));
    }
}

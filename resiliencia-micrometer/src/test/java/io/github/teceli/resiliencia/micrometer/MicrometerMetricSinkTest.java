package io.github.teceli.resiliencia.micrometer;

import io.github.teceli.resiliencia.metrics.ResilienceMetrics;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class MicrometerMetricSinkTest {

    private static final Map<String, String> TAGS = Map.of("name", "orders", "outcome", "PERMITTED");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerMetricSink sink = new MicrometerMetricSink(registry);

    @Test
    void should_addTheAmount_when_counting() {
        sink.count("calls", TAGS, 1);
        sink.count("calls", TAGS, 4);

        assertThat(registry.get("calls").tags("name", "orders", "outcome", "PERMITTED").counter().count())
                .isEqualTo(5);
    }

    @Test
    void should_recordTheDurationWithoutHistogram_when_timing() {
        sink.time("duration", TAGS, Duration.ofMillis(150));

        var timer = registry.get("duration").tag("name", "orders").timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(150);
        assertThat(timer.takeSnapshot().histogramCounts()).isEmpty();
    }

    @Test
    void should_readTheCurrentValue_when_gaugeIsReported() {
        var value = new AtomicInteger(1);
        sink.gauge("active", TAGS, value::get);

        value.set(7);

        assertThat(registry.get("active").gauge().value()).isEqualTo(7);
    }

    @Test
    void should_keepTheGaugeValue_when_garbageIsCollected() {
        sink.gauge("active", TAGS, new AtomicInteger(3)::get);

        System.gc();

        assertThat(registry.get("active").gauge().value()).isEqualTo(3);
    }

    @Test
    void should_registerOneGauge_when_manyThreadsRegisterTheSame() {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                executor.submit(() -> sink.gauge("active", TAGS, () -> 1));
            }
        }

        assertThat(registry.get("active").gauges()).hasSize(1);
    }

    @Test
    void should_removeTheGauge_when_closed() {
        var gauge = sink.gauge("active", TAGS, () -> 1);

        gauge.close();

        assertThat(registry.find("active").gauge()).isNull();
    }

    @Test
    void should_keepTheNewGauge_when_theOldOneIsClosedTwice() {
        var old = sink.gauge("active", TAGS, () -> 1);
        old.close();
        sink.gauge("active", TAGS, () -> 2);

        old.close();

        assertThat(registry.get("active").gauge().value()).isEqualTo(2);
    }

    @Test
    void should_keepTheGaugeOfTheFirstMetrics_when_otherMetricsWithTheSameRegistryAreClosed() {
        var bulkhead = Bulkhead.of("db", BulkheadConfig.of(1));
        var first = new ResilienceMetrics(sink).bind(bulkhead);
        var second = new ResilienceMetrics(new MicrometerMetricSink(registry))
                .bind(Bulkhead.of("db", BulkheadConfig.of(1)));

        second.close();

        var active = bulkhead.call(() -> registry.get("resilience.bulkhead.active_calls").gauge().value());
        assertThat(active).isEqualTo(1);
        first.close();
        assertThat(registry.find("resilience.bulkhead.active_calls").gauge()).isNull();
    }

    @Test
    void should_reportTheReplacement_when_patternIsReplacedWithTheSameName() {
        var metrics = new ResilienceMetrics(sink);
        var old = metrics.bind(Bulkhead.of("db", BulkheadConfig.of(1)));
        var replacement = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(replacement);
        old.close();

        var active = replacement.call(() -> registry.get("resilience.bulkhead.active_calls").gauge().value());

        assertThat(active).isEqualTo(1);
    }

    @Test
    void should_exposeThePatternMetrics_when_patternIsBound() {
        var circuitBreaker = CircuitBreaker.of("orders");
        new ResilienceMetrics(sink).bind(circuitBreaker);

        circuitBreaker.call(() -> "done");

        assertThat(registry.get("resilience.circuitbreaker.state").tag("name", "orders").gauge().value()).isZero();
        assertThat(registry.get("resilience.circuitbreaker.calls").tag("outcome", "SUCCEEDED").timer().count())
                .isEqualTo(1);
    }

    @Test
    void should_throwNullPointerException_when_registryIsNull() {
        assertThatNullPointerException().isThrownBy(() -> new MicrometerMetricSink(null));
    }
}

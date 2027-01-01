package io.github.teceli.resiliencia.test;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class FakeMetricSinkTest {

    private static final Map<String, String> TAGS = Map.of("name", "orders");

    private final FakeMetricSink sink = new FakeMetricSink();

    @Test
    void should_addAmounts_when_countingWithTheSameTags() {
        sink.count("calls", TAGS, 1);
        sink.count("calls", TAGS, 2);
        sink.count("calls", Map.of("name", "payments"), 10);

        assertThat(sink.counter("calls", TAGS)).isEqualTo(3);
    }

    @Test
    void should_returnDurationsInOrder_when_timing() {
        sink.time("duration", TAGS, Duration.ofMillis(2));
        sink.time("duration", TAGS, Duration.ofMillis(1));

        assertThat(sink.timer("duration", TAGS)).containsExactly(Duration.ofMillis(2), Duration.ofMillis(1));
    }

    @Test
    void should_readTheCurrentValue_when_gaugeIsRegistered() {
        var value = new AtomicInteger(1);
        sink.gauge("active", TAGS, value::get);

        value.set(4);

        assertThat(sink.gauge("active", TAGS)).hasValue(4);
    }

    @Test
    void should_returnNothing_when_gaugeIsClosed() {
        sink.gauge("active", TAGS, () -> 1).close();

        assertThat(sink.gauge("active", TAGS)).isEmpty();
    }

    @Test
    void should_keepTheNewGauge_when_theOldOneIsClosed() {
        var old = sink.gauge("active", TAGS, () -> 1);
        sink.gauge("active", TAGS, () -> 2);

        old.close();

        assertThat(sink.gauge("active", TAGS)).hasValue(2);
    }

    @Test
    void should_returnNothing_when_metricWasNeverRecorded() {
        assertThat(sink.counter("calls", TAGS)).isZero();
        assertThat(sink.timer("duration", TAGS)).isEmpty();
        assertThat(sink.gauge("active", TAGS)).isEmpty();
    }
}

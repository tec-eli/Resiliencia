package io.github.teceli.resiliencia.patterns.circuitbreaker;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerConfigTest {

    @Test
    void should_useDefaults_when_nothingConfigured() {
        var config = CircuitBreakerConfig.defaults();

        assertThat(config.failureRateThreshold()).isEqualTo(0.5);
        assertThat(config.slowCallRateThreshold()).isEqualTo(1.0);
        assertThat(config.slowCallDurationThreshold()).isEmpty();
        assertThat(config.slidingWindowSize()).isEqualTo(10);
        assertThat(config.waitDurationInOpenState()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.permittedCallsInHalfOpenState()).isEqualTo(3);
        assertThat(config.maxWaitDurationInHalfOpenState()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.recordOn()).isEmpty();
        assertThat(config.ignoreOn()).isEmpty();
        assertThat(config.recordOnResult()).isEmpty();
    }

    @Test
    void should_keepOtherOptionsAndOriginal_when_optionChanged() {
        var original = CircuitBreakerConfig.defaults()
                .withFailureRateThreshold(0.3)
                .withSlowCallRateThreshold(0.4)
                .withSlowCallDurationThreshold(Duration.ofSeconds(2))
                .withSlidingWindowSize(7)
                .withWaitDurationInOpenState(Duration.ofSeconds(5))
                .withPermittedCallsInHalfOpenState(2)
                .withMaxWaitDurationInHalfOpenState(Duration.ofSeconds(8))
                .withRecordOn(List.of(IOException.class))
                .withIgnoreOn(List.of(IllegalStateException.class));

        var changed = original.withRecordOnResult(String.class, String::isEmpty).withSlidingWindowSize(9);

        assertThat(changed.failureRateThreshold()).isEqualTo(0.3);
        assertThat(changed.slowCallRateThreshold()).isEqualTo(0.4);
        assertThat(changed.slowCallDurationThreshold()).contains(Duration.ofSeconds(2));
        assertThat(changed.slidingWindowSize()).isEqualTo(9);
        assertThat(changed.waitDurationInOpenState()).isEqualTo(Duration.ofSeconds(5));
        assertThat(changed.permittedCallsInHalfOpenState()).isEqualTo(2);
        assertThat(changed.maxWaitDurationInHalfOpenState()).isEqualTo(Duration.ofSeconds(8));
        assertThat(changed.recordOn()).containsExactly(IOException.class);
        assertThat(changed.ignoreOn()).containsExactly(IllegalStateException.class);
        assertThat(changed.recordOnResult())
                .hasValueSatisfying(predicate -> assertThat(predicate).accepts("").rejects("ok", 1, null));
        assertThat(original.slidingWindowSize()).isEqualTo(7);
        assertThat(original.recordOnResult()).isEmpty();
    }

    @Test
    void should_notSeeLaterChanges_when_listIsMutable() {
        var types = new ArrayList<Class<? extends Throwable>>(List.of(IOException.class));
        var config = CircuitBreakerConfig.defaults().withRecordOn(types).withIgnoreOn(types);

        types.clear();

        assertThat(config.recordOn()).containsExactly(IOException.class);
        assertThat(config.ignoreOn()).containsExactly(IOException.class);
    }
}

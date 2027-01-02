package io.github.teceli.resiliencia.patterns.circuitbreaker;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class CircuitBreakerOpenExceptionTest {

    @Test
    void should_throwNullPointerException_when_anArgumentIsNull() {
        assertThatNullPointerException()
                .isThrownBy(() -> CircuitBreakerOpenException.forOpenState(null, Instant.EPOCH, Duration.ZERO))
                .withMessageContaining("name");
        assertThatNullPointerException()
                .isThrownBy(() -> CircuitBreakerOpenException.forOpenState("breaker", null, Duration.ZERO))
                .withMessageContaining("openedAt");
        assertThatNullPointerException()
                .isThrownBy(() -> CircuitBreakerOpenException.forOpenState("breaker", Instant.EPOCH, null))
                .withMessageContaining("remainingWait");
        assertThatNullPointerException()
                .isThrownBy(() -> CircuitBreakerOpenException.forHalfOpenState(null))
                .withMessageContaining("name");
    }

    @Test
    void should_buildException_when_allArgumentsAreValid() {
        var exception = CircuitBreakerOpenException.forOpenState("breaker", Instant.EPOCH, Duration.ofSeconds(5));

        assertThat(exception.name()).isEqualTo("breaker");
        assertThat(exception.openedAt()).contains(Instant.EPOCH);
        assertThat(exception.remainingWait()).contains(Duration.ofSeconds(5));
    }
}

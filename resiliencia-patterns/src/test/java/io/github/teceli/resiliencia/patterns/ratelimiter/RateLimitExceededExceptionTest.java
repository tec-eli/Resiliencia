package io.github.teceli.resiliencia.patterns.ratelimiter;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/**
 * Unit tests for {@link RateLimitExceededException} constructor validation.
 */
class RateLimitExceededExceptionTest {

    @Test
    void should_throwNullPointerException_when_nameIsNull() {
        assertThatNullPointerException()
                .isThrownBy(() -> new RateLimitExceededException(null, 1, Duration.ofMillis(100), Duration.ZERO,
                        Duration.ZERO))
                .withMessageContaining("name");
    }

    @Test
    void should_throwNullPointerException_when_periodIsNull() {
        assertThatNullPointerException()
                .isThrownBy(() -> new RateLimitExceededException("rate-limiter", 1, null, Duration.ZERO, Duration.ZERO))
                .withMessageContaining("period");
    }

    @Test
    void should_throwNullPointerException_when_maxWaitIsNull() {
        assertThatNullPointerException()
                .isThrownBy(() -> new RateLimitExceededException("rate-limiter", 1, Duration.ofMillis(100), null,
                        Duration.ZERO))
                .withMessageContaining("maxWait");
    }

    @Test
    void should_throwNullPointerException_when_estimatedWaitIsNull() {
        assertThatNullPointerException()
                .isThrownBy(() -> new RateLimitExceededException("rate-limiter", 1, Duration.ofMillis(100),
                        Duration.ZERO, null))
                .withMessageContaining("estimatedWait");
    }

    @Test
    void should_buildException_when_allArgumentsAreValid() {
        var exception = new RateLimitExceededException("rate-limiter", 5, Duration.ofSeconds(1), Duration.ofMillis(200),
                Duration.ofMillis(300));

        assertThat(exception.name()).isEqualTo("rate-limiter");
        assertThat(exception.limit()).isEqualTo(5);
        assertThat(exception.period()).isEqualTo(Duration.ofSeconds(1));
        assertThat(exception.maxWait()).isEqualTo(Duration.ofMillis(200));
        assertThat(exception.estimatedWait()).isEqualTo(Duration.ofMillis(300));
    }
}

package io.github.teceli.resiliencia.patterns.ratelimiter;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class RateLimiterConfigTest {

    @Test
    void should_keepOtherOptionsAndOriginal_when_optionChanged() {
        var original = RateLimiterConfig.of(10, Duration.ofSeconds(1));

        var changed = original.withMaxWait(Duration.ofMillis(50)).withLimit(20).withPeriod(Duration.ofSeconds(2));

        assertThat(changed.limit()).isEqualTo(20);
        assertThat(changed.period()).isEqualTo(Duration.ofSeconds(2));
        assertThat(changed.maxWait()).isEqualTo(Duration.ofMillis(50));
        assertThat(original.limit()).isEqualTo(10);
        assertThat(original.period()).isEqualTo(Duration.ofSeconds(1));
        assertThat(original.maxWait()).isZero();
    }

    @Test
    void should_rejectInvalidValues_when_configured() {
        var config = RateLimiterConfig.of(1, Duration.ofSeconds(1));

        assertThatIllegalArgumentException().isThrownBy(() -> config.withLimit(0));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withPeriod(Duration.ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withMaxWait(Duration.ofNanos(-1)));
        assertThatNullPointerException().isThrownBy(() -> config.withPeriod(null));
        assertThatNullPointerException().isThrownBy(() -> config.withMaxWait(null));
        assertThatNullPointerException().isThrownBy(() -> config.withClock(null));
    }
}

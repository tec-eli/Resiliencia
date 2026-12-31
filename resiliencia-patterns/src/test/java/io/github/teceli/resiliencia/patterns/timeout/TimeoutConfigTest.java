package io.github.teceli.resiliencia.patterns.timeout;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class TimeoutConfigTest {

    @Test
    void should_keepOtherOptionsAndOriginal_when_optionChanged() {
        var original = TimeoutConfig.of(Duration.ofSeconds(1));

        var changed = original.withCancelOnTimeout(false).withTimeout(Duration.ofSeconds(2));

        assertThat(changed.cancelOnTimeout()).isFalse();
        assertThat(changed.timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(original.cancelOnTimeout()).isTrue();
        assertThat(original.timeout()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void should_rejectInvalidValues_when_configured() {
        var config = TimeoutConfig.of(Duration.ofSeconds(1));

        assertThatIllegalArgumentException().isThrownBy(() -> config.withTimeout(Duration.ZERO));
        assertThatNullPointerException().isThrownBy(() -> config.withTimeout(null));
        assertThatNullPointerException().isThrownBy(() -> config.withClock(null));
    }
}

package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.spi.Clock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class BulkheadConfigTest {

    @Test
    void should_useDefaults_when_onlyLimitGiven() {
        var config = BulkheadConfig.of(20);

        assertThat(config.maxConcurrentCalls()).isEqualTo(20);
        assertThat(config.maxWait()).isZero();
        assertThat(config.clock()).isSameAs(Clock.systemClock());
    }

    @Test
    void should_keepOtherOptionsAndOriginal_when_optionChanged() {
        var original = BulkheadConfig.of(20);
        var clock = new FixedClock();

        var changed = original.withMaxWait(Duration.ofMillis(50)).withClock(clock).withMaxConcurrentCalls(5);

        assertThat(changed.maxConcurrentCalls()).isEqualTo(5);
        assertThat(changed.maxWait()).isEqualTo(Duration.ofMillis(50));
        assertThat(changed.clock()).isSameAs(clock);
        assertThat(original.maxConcurrentCalls()).isEqualTo(20);
        assertThat(original.maxWait()).isZero();
        assertThat(original.clock()).isSameAs(Clock.systemClock());
    }

    @Test
    void should_rejectInvalidValues_when_configured() {
        var config = BulkheadConfig.of(1);

        assertThatIllegalArgumentException().isThrownBy(() -> BulkheadConfig.of(0));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withMaxConcurrentCalls(0));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withMaxWait(Duration.ofNanos(-1)));
        assertThatNullPointerException().isThrownBy(() -> config.withMaxWait(null));
        assertThatNullPointerException().isThrownBy(() -> config.withClock(null));
    }

    private static final class FixedClock implements Clock {

        @Override
        public Instant instant() {
            return Instant.EPOCH;
        }

        @Override
        public long nanoTime() {
            return 0;
        }

        @Override
        public void sleep(Duration duration) {
            throw new UnsupportedOperationException("not used");
        }
    }
}

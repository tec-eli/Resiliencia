package io.github.teceli.resiliencia.patterns.retry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class RetryConfigTest {

    @Test
    void should_useDefaults_when_nothingConfigured() {
        var config = RetryConfig.defaults();

        assertThat(config.maxAttempts()).isEqualTo(3);
        assertThat(config.initialDelay()).isEqualTo(Duration.ofMillis(100));
        assertThat(config.backoffMultiplier()).isEqualTo(2.0);
        assertThat(config.maxDelay()).isEmpty();
        assertThat(config.jitter()).isZero();
        assertThat(config.overallDeadline()).isEmpty();
        assertThat(config.shouldRetry())
                .accepts(new IOException(), new UncheckedIOException(new IOException()))
                .rejects(new IllegalStateException());
    }

    @Test
    void should_keepOtherOptionsAndOriginal_when_optionChanged() {
        var original = RetryConfig.defaults().withMaxAttempts(5).withBackoffMultiplier(1.5).withJitter(0.2);

        var changed = original
                .withInitialDelay(Duration.ofMillis(10))
                .withMaxDelay(Duration.ofSeconds(1))
                .withOverallDeadline(Duration.ofSeconds(9))
                .withShouldRetry(failure -> true);

        assertThat(changed.maxAttempts()).isEqualTo(5);
        assertThat(changed.backoffMultiplier()).isEqualTo(1.5);
        assertThat(changed.jitter()).isEqualTo(0.2);
        assertThat(changed.initialDelay()).isEqualTo(Duration.ofMillis(10));
        assertThat(changed.maxDelay()).contains(Duration.ofSeconds(1));
        assertThat(changed.overallDeadline()).contains(Duration.ofSeconds(9));
        assertThat(changed.shouldRetry()).accepts(new IllegalStateException());
        assertThat(original.initialDelay()).isEqualTo(Duration.ofMillis(100));
        assertThat(original.maxDelay()).isEmpty();
    }

    @Test
    void should_acceptAMoreGeneralPredicate_when_shouldRetryConfigured() {
        Predicate<Object> mentionsTimeout = value -> value.toString().contains("timeout");

        var config = RetryConfig.defaults().withShouldRetry(mentionsTimeout);

        assertThat(config.shouldRetry())
                .accepts(new IllegalStateException("timeout"))
                .rejects(new IOException("refused"));
    }

    @Test
    void should_acceptAPredicateOfThrowable_when_shouldRetryConfigured() {
        Predicate<Throwable> isIoFailure = failure -> failure instanceof IOException;

        Predicate<Exception> shouldRetry = RetryConfig.defaults().withShouldRetry(isIoFailure).shouldRetry();

        assertThat(shouldRetry).accepts(new IOException()).rejects(new IllegalStateException());
    }

    @Test
    void should_rejectInvalidValues_when_configured() {
        var config = RetryConfig.defaults();

        assertThatIllegalArgumentException().isThrownBy(() -> config.withMaxAttempts(0));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withBackoffMultiplier(0.9));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withJitter(1.1));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withJitter(-0.1));
        assertThatNullPointerException().isThrownBy(() -> config.withShouldRetry(null));
        assertThatNullPointerException().isThrownBy(() -> config.withClock(null));
    }
}

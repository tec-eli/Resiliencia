package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManualClockTest {

    @Test
    void should_rejectNegativeSleep() throws InterruptedException {
        var clock = ManualClock.create();

        assertThatIllegalArgumentException().isThrownBy(() -> clock.sleep(Duration.ofMillis(-1)));
    }

    @Test
    void should_throwAndNotAdvance_when_sleepingWhileInterrupted() throws InterruptedException {
        var clock = ManualClock.create();
        Thread.currentThread().interrupt();

        assertThatThrownBy(() -> clock.sleep(Duration.ofMillis(10))).isInstanceOf(InterruptedException.class);
        assertThat(clock.nanoTime()).isZero();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void should_startAtGivenInstant_when_createdWithStartingAt() {
        var start = Instant.parse("2026-07-01T12:00:00Z");

        var clock = ManualClock.startingAt(start);

        assertThat(clock.instant()).isEqualTo(start);
    }

    @Test
    void should_moveForward_when_advanced() {
        var clock = ManualClock.create();
        var before = clock.instant();

        clock.advance(Duration.ofSeconds(5));

        assertThat(clock.instant()).isEqualTo(before.plusSeconds(5));
    }

    @Test
    void should_stopAtTheFurthestTime_when_advancedByAnUnrepresentableDuration() {
        var clock = ManualClock.create();

        clock.advance(Duration.ofSeconds(Long.MAX_VALUE));
        clock.advance(Duration.ofSeconds(1));

        assertThat(clock.instant()).isEqualTo(Instant.MAX);
        assertThat(clock.nanoTime()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_advanceInsteadOfBlocking_when_sleepCalled() throws InterruptedException {
        var clock = ManualClock.create();
        var before = clock.instant();

        clock.sleep(Duration.ofMillis(250));

        assertThat(clock.instant()).isEqualTo(before.plusMillis(250));
    }

    @Test
    void should_advanceByTheExactDuration_when_sleepingLessThanAMillisecond() throws InterruptedException {
        var clock = ManualClock.create();

        clock.sleep(Duration.ofNanos(1_500));

        assertThat(clock.nanoTime()).isEqualTo(1_500);
    }

    @Test
    void should_rejectNegativeDuration_when_sleeping() {
        var clock = ManualClock.create();

        assertThatIllegalArgumentException().isThrownBy(() -> clock.sleep(Duration.ofNanos(-1)));
    }

    @Test
    void should_rejectNegativeDuration_when_advanced() {
        var clock = ManualClock.create();

        assertThatIllegalArgumentException()
            .isThrownBy(() -> clock.advance(Duration.ofMillis(-1)));
    }

    @Test
    void should_makeRetryBackoffInstant_when_pluggedIntoRetry() {
        var clock = ManualClock.create();
        var attempts = new AtomicInteger(0);
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(60_000))
                .withShouldRetry(e -> true)
                .withClock(clock));

        var result = retry.call(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new RuntimeException("Simulated failure");
            }
            return "recovered";
        });

        assertThat(result).isEqualTo("recovered");
        // Both one-minute backoffs elapsed on the manual clock, not on the wall clock.
        assertThat(clock.instant())
                .isEqualTo(ManualClock.create().instant().plus(Duration.ofMinutes(3)));
    }
}

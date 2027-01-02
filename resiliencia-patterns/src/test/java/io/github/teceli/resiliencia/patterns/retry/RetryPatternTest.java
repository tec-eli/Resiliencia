package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.spi.Clock;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the Retry pattern MVP.
 * Demonstrates Policy + Retry + synchronous execution working together.
 */
class RetryPatternTest {
    @Test
    void should_rejectNaNBackoffSettings() {
        var config = RetryConfig.defaults();

        assertThatIllegalArgumentException().isThrownBy(() -> config.withBackoffMultiplier(Double.NaN));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withJitter(Double.NaN));
    }

    @Test
    void should_reportRetryKind_when_patternKindQueried() {
        var retry = Retry.of("retry-under-test");

        assertThat(retry.patternKind()).isEqualTo(PatternKind.RETRY);
    }

    @Test
    void should_succeedAfterRetry_when_operationFailsInitially() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var result = retry.call(() -> {
            var value = counter.incrementAndGet();
            if (value < 2) {
                throw new RuntimeException("Simulated failure");
            }
            return "Success on attempt " + value;
        });

        assertThat(result).isEqualTo("Success on attempt 2");
        assertThat(counter.get()).isEqualTo(2);
    }

    @Test
    void should_reportItAndNotRetry_when_operationThrowsAnError() {
        var events = new ArrayList<RetryEvent>();
        var attempts = new AtomicInteger();
        var error = new StackOverflowError();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults().withShouldRetry(e -> true));
        retry.events().subscribe(events::add);

        var thrown = assertThrows(StackOverflowError.class, () -> retry.call(() -> {
            attempts.incrementAndGet();
            throw error;
        }));

        assertThat(thrown).isSameAs(error);
        assertThat(attempts).hasValue(1);
        assertThat(events).satisfiesExactly(
                event -> assertThat(event).isInstanceOfSatisfying(RetryEvent.AttemptFailed.class,
                        failed -> assertThat(failed.failure()).isSameAs(error)),
                event -> assertThat(event).isInstanceOfSatisfying(RetryEvent.NotRetryable.class, ended -> {
                    assertThat(ended.attempt()).isEqualTo(1);
                    assertThat(ended.failure()).isSameAs(error);
                }));
    }

    @Test
    void should_exhaustRetries_when_allAttemptsFail() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var failure = new RuntimeException("Always fails");

        var exception = assertThrows(RuntimeException.class, () -> retry.call(() -> {
            counter.incrementAndGet();
            throw failure;
        }));

        assertThat(exception).isSameAs(failure);

        assertThat(counter.get()).isEqualTo(3);
    }

    @Test
    void should_throwTheOriginalFailure_when_shouldRetryDeclines() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10)));

        assertThatIllegalStateException().isThrownBy(() -> retry.call(() -> {
            counter.incrementAndGet();
            throw new IllegalStateException("Not retryable");
        })).withMessage("Not retryable");

        assertThat(counter.get()).isEqualTo(1);
    }

    @Test
    void should_retryUpToDefaultMaxAttempts_when_operationThrowsUncheckedIOException() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withInitialDelay(Duration.ofMillis(1)));
        var defaultMaxAttempts = retry.config().maxAttempts();

        assertThrows(UncheckedIOException.class, () -> retry.call(() -> {
            counter.incrementAndGet();
            throw new UncheckedIOException(new IOException("connection reset"));
        }));

        assertThat(counter.get()).isEqualTo(defaultMaxAttempts);
    }

    @Test
    void should_emitRejectedEvent_when_shouldRetryDeclines() {
        var events = new ArrayList<RetryEvent>();

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10)));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent re) {
                events.add(re);
            }
        });

        assertThrows(IllegalStateException.class, () -> retry.call(() -> {
            throw new IllegalStateException("Not retryable");
        }));

        assertThat(events).satisfiesExactly(
                first -> assertThat(first).isInstanceOf(RetryEvent.AttemptFailed.class),
                second -> assertThat(second).isInstanceOf(RetryEvent.NotRetryable.class));
    }

    @Test
    void should_returnRealFailure_when_shouldRetryThrows() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> {
                    throw new RuntimeException("boom");
                }));

        var outcome = retry.outcome(() -> {
            throw new IllegalStateException("real failure");
        });

        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class,
            failure -> assertThat(failure.cause()).isInstanceOf(IllegalStateException.class));
    }

    @Test
    void should_stopRetrying_when_overallDeadlineElapsed() {
        var clock = new RecordingClock();
        var events = new ArrayList<RetryEvent>();

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(5)
                .withInitialDelay(Duration.ofMillis(100))
                .withOverallDeadline(Duration.ofMillis(150))
                .withShouldRetry(e -> true)
                .withClock(clock));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent re) {
                events.add(re);
            }
        });

        assertThrows(RuntimeException.class, () -> retry.call(() -> {
            throw new RuntimeException("Always fails");
        }));

        assertThat(events).last().isInstanceOfSatisfying(RetryEvent.Exhausted.class, exhausted ->
                assertThat(exhausted.attempt()).isEqualTo(2));
    }

    @Test
    void should_notSleep_when_backoffReachesOverallDeadline() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(60_000))
                .withOverallDeadline(Duration.ofMillis(1_000))
                .withShouldRetry(e -> true)
                .withClock(clock));

        var attempts = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> retry.call(() -> {
            attempts.incrementAndGet();
            throw new RuntimeException("Always fails");
        }));

        assertThat(attempts).hasValue(1);
        assertThat(clock.sleeps).isEmpty();
    }

    @Test
    void should_returnFailureUntilAttemptsExhausted_when_overallDeadlineOverflows() {
        var attempts = new AtomicInteger();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withOverallDeadline(Duration.ofMillis(Long.MAX_VALUE))
                .withShouldRetry(e -> true)
                .withClock(new RecordingClock()));

        var outcome = retry.outcome(() -> {
            attempts.incrementAndGet();
            throw new RuntimeException("Always fails");
        });

        assertThat(outcome).isInstanceOf(Outcome.Failure.class);
        assertThat(attempts).hasValue(3);
    }

    @Test
    void should_reportHasOwnDeadline_when_overallDeadlineConfigured() {
        var withDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withOverallDeadline(Duration.ofMillis(1_000)));
        var withoutDeadline = Retry.of("retry-under-test");

        assertThat(withDeadline.hasOwnDeadline()).isTrue();
        assertThat(withoutDeadline.hasOwnDeadline()).isFalse();
    }

    @Test
    void should_reportHasOwnDeadline_when_overallDeadlineConfiguredWithLongMaxValue() {
        var withDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withOverallDeadline(Duration.ofMillis(Long.MAX_VALUE)));

        assertThat(withDeadline.hasOwnDeadline()).isTrue();
    }

    @Test
    void should_emitEvents_when_retryOccurs() {
        var counter = new AtomicInteger(0);
        var events = new ArrayList<RetryEvent>();

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent re) {
                events.add(re);
            }
        });

        retry.call(() -> {
            var value = counter.incrementAndGet();
            if (value < 2) {
                throw new RuntimeException("Fail attempt " + value);
            }
            return "Success";
        });

        assertThat(events).satisfiesExactly(
                first -> assertThat(first).isInstanceOf(RetryEvent.AttemptFailed.class),
                second -> assertThat(second).isInstanceOf(RetryEvent.Succeeded.class));
    }

    @Test
    void should_returnOutcome_when_usingOutcomeMethod() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var outcome = retry.outcome(() -> {
            var value = counter.incrementAndGet();
            if (value < 2) {
                throw new RuntimeException("Fail first attempt");
            }
            return "Success";
        });

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Success.class, s ->
                        assertThat(s.value()).isEqualTo("Success"));
    }

    @Test
    void should_returnFailureWithOriginalCause_when_usingOutcomeMethod() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var cause = new RuntimeException("Always fails");
        var outcome = retry.outcome(() -> {
            throw cause;
        });

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isSameAs(cause));
    }

    @Test
    void should_respectBackoffMultiplier_when_configured() {
        // Asserts relative growth instead of absolute delays to avoid CI timing flakiness.
        var attemptTimestamps = new ArrayList<Long>();

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(4)
                .withInitialDelay(Duration.ofMillis(10))
                .withBackoffMultiplier(2.0)
                .withShouldRetry(e -> true));

        try {
            retry.call(() -> {
                attemptTimestamps.add(System.nanoTime());
                throw new RuntimeException("Always fails");
            });
        } catch (Exception ignored) {
            // Exhausted after 4 attempts; only the timing between attempts matters here.
        }

        assertThat(attemptTimestamps).hasSize(4);

        var delaysMs = new ArrayList<Long>();
        for (var i = 1; i < attemptTimestamps.size(); i++) {
            delaysMs.add((attemptTimestamps.get(i) - attemptTimestamps.get(i - 1)) / 1_000_000);
        }

        // Expected delays are ~10ms, ~20ms, ~40ms; assert the increasing trend rather than
        // absolute wall-clock bounds, since exact timing is not guaranteed under CI load.
        assertThat(delaysMs.get(1)).isGreaterThan(delaysMs.get(0));
        assertThat(delaysMs.get(2)).isGreaterThan(delaysMs.get(1));
    }

    @Test
    void should_capBackoffDelays_when_maxDelayConfigured() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(4)
                .withInitialDelay(Duration.ofMillis(100))
                .withBackoffMultiplier(10.0)
                .withMaxDelay(Duration.ofMillis(250))
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            throw new RuntimeException("Always fails");
        });

        assertThat(clock.sleeps).containsExactly(
                Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(250));
    }

    @Test
    void should_randomizeDelayWithinBounds_when_jitterConfigured() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(1_000))
                .withJitter(0.5)
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            throw new RuntimeException("Always fails");
        });

        assertThat(clock.sleeps).hasSize(1);
        assertThat(clock.sleeps.getFirst()).isBetween(Duration.ofMillis(500), Duration.ofMillis(1_500));
    }

    @Test
    void should_neverExceedMaxDelay_when_jitterAndMaxDelayCombined() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(5)
                .withInitialDelay(Duration.ofMillis(100))
                .withJitter(1.0)
                .withMaxDelay(Duration.ofMillis(100))
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            throw new RuntimeException("Always fails");
        });

        assertThat(clock.sleeps).hasSize(4).allSatisfy(sleep ->
                assertThat(sleep).isBetween(Duration.ZERO, Duration.ofMillis(100)));
    }

    @Test
    void should_keepSpreadingWaits_when_delayHasReachedMaxDelay() {
        var clock = new RecordingClock();
        var maxDelay = Duration.ofMillis(100);
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(1_001)
                .withInitialDelay(Duration.ofSeconds(1))
                .withJitter(0.5)
                .withMaxDelay(maxDelay)
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            throw new RuntimeException("Always fails");
        });

        assertThat(clock.sleeps).hasSize(1_000).allSatisfy(sleep ->
                assertThat(sleep).isBetween(Duration.ofMillis(50), maxDelay));
        assertThat(clock.sleeps).filteredOn(maxDelay::equals).hasSizeLessThan(10);
    }

    @Test
    void should_rejectInvalidJitterAndMaxDelay_when_configured() {
        assertThatIllegalArgumentException()
            .isThrownBy(() ->
                Retry.of("retry-under-test", RetryConfig.defaults().withJitter(-0.1)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withJitter(1.1)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withMaxDelay(Duration.ofMillis(-1))));
    }

    @Test
    void should_rejectNegativeOverallDeadline_when_configured() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> RetryConfig.defaults().withOverallDeadline(Duration.ofMillis(-1)));
    }

    @Test
    void should_returnOperationResult_when_listenerThrowsException() {
        var retry = Retry.of("retry-under-test");
        retry.events().subscribe(event -> {
            throw new IllegalStateException("listener boom");
        });

        assertThat(retry.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_neverRetry_when_maxAttemptsIsOne_evenForARetryableException() {
        var counter = new AtomicInteger(0);
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(1)
                .withShouldRetry(e -> true));

        assertThrows(RuntimeException.class, () -> retry.call(() -> {
            counter.incrementAndGet();
            throw new RuntimeException("Always fails");
        }));

        assertThat(counter.get())
                .as("maxAttempts(1) disables retrying entirely, even though shouldRetry allows it")
                .isEqualTo(1);
    }

    @Test
    void should_stopAtWhicheverComesFirst_when_overallDeadlineJitterAndMaxDelayAllConfigured() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(10)
                .withInitialDelay(Duration.ofMillis(100))
                .withBackoffMultiplier(2.0)
                .withJitter(0.5)
                .withMaxDelay(Duration.ofMillis(150))
                .withOverallDeadline(Duration.ofMillis(300))
                .withShouldRetry(e -> true)
                .withClock(clock));
        var attempts = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> retry.call(() -> {
            attempts.incrementAndGet();
            throw new RuntimeException("Always fails");
        }));

        assertThat(clock.sleeps).allSatisfy(sleep ->
                assertThat(sleep).isBetween(Duration.ZERO, Duration.ofMillis(150)));
        assertThat(attempts).hasValueLessThan(10);
    }

    @Test
    void should_throwNullPointerException_when_listenerIsNull() {
        assertThatNullPointerException()
            .isThrownBy(() -> Retry.of("retry-under-test").events().subscribe(null));
    }

    @Test
    void should_preserveRealCauseAndInterruptFlag_when_interruptedDuringBackoff() {
        var cause = new RuntimeException("Always fails");
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true)
                .withClock(new InterruptingClock()));

        var outcome = retry.outcome(() -> {
            throw cause;
        });

        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(failure.cause()).isInstanceOf(CancelledException.class).hasCause(cause));
        assertThat(Thread.interrupted()).isTrue();
    }

    @Test
    void should_throwCancelledException_when_interruptedDuringBackoff() {
        var cause = new RuntimeException("Always fails");
        var events = new ArrayList<RetryEvent>();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true)
                .withClock(new InterruptingClock()));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent re) {
                events.add(re);
            }
        });

        var exception = assertThrows(CancelledException.class, () -> retry.call(() -> {
            throw cause;
        }));

        assertThat(exception).hasCause(cause);
        assertThat(Thread.interrupted()).isTrue();
        assertThat(events).last().isInstanceOfSatisfying(RetryEvent.Interrupted.class, interrupted ->
                assertThat(interrupted.failure()).isSameAs(cause));
    }

    @Test
    void should_emitNotRetryable_when_shouldRetryDeclinesOnLastAttempt() {
        var counter = new AtomicInteger(0);

        var events = new ArrayList<RetryEvent>();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(1)
                .withInitialDelay(Duration.ofMillis(10)));
        retry.events().subscribe(events::add);

        assertThatIllegalStateException().isThrownBy(() -> retry.call(() -> {
            counter.incrementAndGet();
            throw new IllegalStateException("Not retryable");
        })).withMessage("Not retryable");

        assertThat(counter.get()).isEqualTo(1);
        assertThat(events).last().isInstanceOf(RetryEvent.NotRetryable.class);
    }

    @Test
    void should_rejectInvalidMaxAttemptsInitialDelayAndBackoffMultiplier_when_configured() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withMaxAttempts(0)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> RetryConfig.defaults().withInitialDelay(Duration.ofMillis(-1)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withBackoffMultiplier(0.9)));
    }

    @Test
    void should_rejectNullShouldRetryAndClock_when_configured() {
        assertThatNullPointerException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withShouldRetry(null)));
        assertThatNullPointerException()
            .isThrownBy(() -> Retry.of("retry-under-test", RetryConfig.defaults().withClock(null)));
    }

    @Test
    void should_rejectNullName_when_created() {
        assertThatNullPointerException()
            .isThrownBy(() -> Retry.of(null));
    }

    @Test
    void should_waitTheExactDurations_when_configuredWithDuration() {
        var clock = new RecordingClock();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(4)
                .withInitialDelay(Duration.ofNanos(1_500))
                .withMaxDelay(Duration.ofNanos(4_000))
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            throw new RuntimeException("Always fails");
        });

        assertThat(clock.sleeps)
                .containsExactly(Duration.ofNanos(1_500), Duration.ofNanos(3_000), Duration.ofNanos(4_000));
    }

    @Test
    void should_stopRetrying_when_nextWaitReachesDeadlineConfiguredWithDuration() {
        var clock = new RecordingClock();
        var attempts = new AtomicInteger();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(10)
                .withInitialDelay(Duration.ofMillis(100))
                .withBackoffMultiplier(1.0)
                .withOverallDeadline(Duration.ofMillis(250))
                .withShouldRetry(e -> true)
                .withClock(clock));

        retry.outcome(() -> {
            attempts.incrementAndGet();
            throw new RuntimeException("Always fails");
        });

        assertThat(attempts).hasValue(3);
        assertThat(retry.hasOwnDeadline()).isTrue();
    }

    @Test
    void should_acceptDurationsBeyondTheNanosecondRange_when_configured() {
        var forever = Duration.ofSeconds(Long.MAX_VALUE);
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withInitialDelay(Duration.ofMillis(1))
                .withMaxDelay(forever)
                .withOverallDeadline(forever)
                .withShouldRetry(e -> true)
                .withClock(new RecordingClock()));
        var attempts = new AtomicInteger();

        var result = retry.call(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new RuntimeException("Fails twice");
            }
            return "recovered";
        });

        assertThat(result).isEqualTo("recovered");
    }

    @Test
    void should_rejectNegativeAndNullDurations_when_configured() {
        var config = RetryConfig.defaults();
        var negative = Duration.ofNanos(-1);

        assertThatIllegalArgumentException().isThrownBy(() -> config.withInitialDelay(negative));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withMaxDelay(negative));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withOverallDeadline(negative));
        assertThatNullPointerException().isThrownBy(() -> config.withInitialDelay(null));
        assertThatNullPointerException().isThrownBy(() -> config.withMaxDelay(null));
        assertThatNullPointerException().isThrownBy(() -> config.withOverallDeadline(null));
    }

    @Test
    void should_throwTheCheckedExceptionUnwrapped_when_attemptsRunOut() {
        var failure = new IOException("connection reset");
        var attempts = new AtomicInteger();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults().withInitialDelay(Duration.ZERO));

        var thrown = assertThrows(IOException.class, () -> retry.call(() -> {
            attempts.incrementAndGet();
            throw failure;
        }));

        assertThat(thrown).isSameAs(failure);
        assertThat(attempts).hasValue(3);
    }

    @Test
    void should_stopAndThrowCancelledException_when_attemptIsInterrupted() {
        var attempts = new AtomicInteger();
        var events = new ArrayList<RetryEvent>();
        var interruption = new InterruptedException("cancelled");
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withInitialDelay(Duration.ZERO)
                .withShouldRetry(e -> true));
        retry.events().subscribe(events::add);

        var thrown = assertThrows(CancelledException.class, () -> retry.call(() -> {
            attempts.incrementAndGet();
            throw interruption;
        }));

        assertThat(Thread.interrupted()).isTrue();
        assertThat(thrown).hasCause(interruption);
        assertThat(attempts).hasValue(1);
        assertThat(events).last().isInstanceOf(RetryEvent.Interrupted.class);
    }

    @Test
    void should_throwTheFailureOfTheAttemptThatRan_when_laterAttemptIsRejected() {
        var failure = new IllegalStateException("downstream failed");
        var rejection = new CustomRejection();
        var attempts = new AtomicInteger();
        var events = new ArrayList<RetryEvent>();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withInitialDelay(Duration.ZERO)
                .withShouldRetry(e -> true));
        retry.events().subscribe(events::add);

        var thrown = assertThrows(IllegalStateException.class, () -> retry.call(() -> {
            throw attempts.incrementAndGet() == 1 ? failure : rejection;
        }));

        assertThat(thrown).isSameAs(failure);
        assertThat(attempts).hasValue(3);
        assertThat(events).last().isInstanceOfSatisfying(RetryEvent.Exhausted.class, exhausted ->
                assertThat(exhausted.failure()).isSameAs(rejection));
    }

    @Test
    void should_throwTheRejection_when_everyAttemptIsRejected() {
        var rejection = new CustomRejection();
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withInitialDelay(Duration.ZERO)
                .withShouldRetry(e -> true));

        var thrown = assertThrows(RejectedException.class, () -> retry.call(() -> {
            throw rejection;
        }));

        assertThat(thrown).isSameAs(rejection);
    }

    private static final class CustomRejection extends RejectedException {
        private CustomRejection() {
            super("custom", "rejected");
        }
    }

    /**
     * Deterministic clock recording each requested sleep instead of blocking, so backoff
     * math can be asserted exactly and instantly.
     */
    private static final class RecordingClock implements Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        private long nanos;
        final List<Duration> sleeps = new ArrayList<>();

        @Override
        public synchronized Instant instant() {
            return now;
        }

        @Override
        public synchronized long nanoTime() {
            return nanos;
        }

        @Override
        public synchronized void sleep(Duration duration) {
            sleeps.add(duration);
            now = now.plus(duration);
            nanos += duration.toNanos();
        }
    }

    /**
     * Simulates a thread interrupt arriving during backoff, without actually blocking the test.
     */
    private static final class InterruptingClock implements Clock {
        @Override
        public Instant instant() {
            return Instant.parse("2026-01-01T00:00:00Z");
        }

        @Override
        public long nanoTime() {
            return 0L;
        }

        @Override
        public void sleep(Duration duration) throws InterruptedException {
            throw new InterruptedException("Simulated interrupt during backoff");
        }
    }
}

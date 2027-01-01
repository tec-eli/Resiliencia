package io.github.teceli.resiliencia.patterns.circuitbreaker;

import java.io.UncheckedIOException;
import java.io.IOException;
import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import io.github.teceli.resiliencia.patterns.internal.Failures;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimitExceededException;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the CircuitBreaker pattern: state machine transitions (Closed/Open/HalfOpen),
 * failure- and slow-call-rate thresholds, exception filtering, permit limiting in HalfOpen, and
 * event emission.
 */
class CircuitBreakerPatternTest {

    private static final Duration WAIT_DURATION = Duration.ofSeconds(30);
    private static final Duration MAX_WAIT_IN_HALF_OPEN = Duration.ofSeconds(60);
    private static final Duration SLOW_THRESHOLD = Duration.ofMillis(100);

    @Test
    void should_stayClosed_when_retryWrapsAnIgnoredException() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withIgnoreOn(List.of(IllegalArgumentException.class)));
        var retry = Retry.of("retry");

        for (int i = 0; i < 2; i++) {
            circuitBreaker.outcome(() -> retry.call(() -> {
                throw new IllegalArgumentException("client error");
            }));
        }

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_openCircuit_when_retryExhaustsOnARecordedException() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withRecordOn(List.of(UncheckedIOException.class)));
        var retry = Retry.of("retry", RetryConfig.defaults().withInitialDelay(Duration.ZERO));

        for (int i = 0; i < 2; i++) {
            circuitBreaker.outcome(() -> retry.call(() -> {
                throw new UncheckedIOException(new IOException("down"));
            }));
        }

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_reportTestCallFailed_when_halfOpenCircuitReopens() {
        var clock = new ManualClock();
        var reasons = new ArrayList<CircuitBreakerEvent.Reason>();
        var circuitBreaker = halfOpenAfterWait(clock, reasons);

        circuitBreaker.outcome(() -> {
            throw new IllegalStateException("still down");
        });

        assertThat(reasons).containsExactly(
                CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED, CircuitBreakerEvent.Reason.TEST_CALL_FAILED);
    }

    @Test
    void should_reportHalfOpenTimeout_when_testCallNeverFinishes() {
        var clock = new ManualClock();
        var reasons = new ArrayList<CircuitBreakerEvent.Reason>();
        var circuitBreaker = halfOpenAfterWait(clock, reasons);

        circuitBreaker.outcome(() -> {
            clock.advance(MAX_WAIT_IN_HALF_OPEN);
            return circuitBreaker.outcome(() -> "rejected");
        });

        assertThat(reasons).containsExactly(
                CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED, CircuitBreakerEvent.Reason.HALF_OPEN_TIMEOUT);
    }

    private static CircuitBreaker halfOpenAfterWait(ManualClock clock, List<CircuitBreakerEvent.Reason> reasons) {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withMaxWaitDurationInHalfOpenState(MAX_WAIT_IN_HALF_OPEN)
                .withClock(clock));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Opened opened) {
                reasons.add(opened.reason());
            }
        });
        circuitBreaker.outcome(() -> {
            throw new IllegalStateException("down");
        });
        clock.advance(WAIT_DURATION);
        return circuitBreaker;
    }

    @Test
    void should_notRecordCall_when_operationThrowsInterruptedException() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));

        var outcome = circuitBreaker.outcome(() -> {
            throw new InterruptedException("cancelled");
        });

        assertThat(Thread.interrupted()).isTrue();
        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class,
                failure -> assertThat(failure.cause()).isInstanceOf(CancelledException.class));
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_recordFailureInNewWindow_when_recordedWhileClosing() {
        var clock = new ManualClock();
        var reference = new AtomicReference<CircuitBreaker>();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withClock(clock));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Closed) {
                reference.get().outcome(CircuitBreakerPatternTest::boom);
            }
        });
        reference.set(circuitBreaker);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        clock.advance(WAIT_DURATION);

        circuitBreaker.outcome(() -> "ok");

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_rejectNaNThresholds() {
        var config = CircuitBreakerConfig.defaults();

        assertThatIllegalArgumentException().isThrownBy(() -> config.withFailureRateThreshold(Double.NaN));
        assertThatIllegalArgumentException().isThrownBy(() -> config.withSlowCallRateThreshold(Double.NaN));
    }

    @Test
    void should_returnValue_when_circuitIsClosed() {
        var circuitBreaker = CircuitBreaker.of("test");

        var result = circuitBreaker.call(() -> "done");

        assertThat(result).isEqualTo("done");
    }

    @Test
    void should_notOpenCircuit_when_slidingWindowNotYetFull() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(4)
                .withFailureRateThreshold(0.5));

        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));
        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        // Window holds only 2/4 calls: thresholds are not evaluated yet, the operation still runs.
        assertThat(circuitBreaker.call(() -> "still closed")).isEqualTo("still closed");
    }

    @Test
    void should_openCircuit_when_failureRateThresholdExceeded() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(4)
                .withFailureRateThreshold(0.5));

        circuitBreaker.outcome(() -> "ok");
        circuitBreaker.outcome(() -> "ok");
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);

        var executed = new AtomicInteger(0);
        assertThrows(CircuitBreakerOpenException.class, () -> circuitBreaker.call(() -> {
            executed.incrementAndGet();
            return "rejected";
        }));
        assertThat(executed.get()).isZero();
    }

    @Test
    void should_openCircuit_when_slowCallRateThresholdExceeded() {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(1.0)
                .withSlowCallRateThreshold(0.5)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD)
                .withClock(clock));

        circuitBreaker.outcome(() -> {
            clock.advance(SLOW_THRESHOLD.plusMillis(50));
            return "slow";
        });
        circuitBreaker.outcome(() -> "fast");

        assertThrows(CircuitBreakerOpenException.class, () ->
            circuitBreaker.call(() -> "rejected"));
    }

    @Test
    void should_notTreatCallsAsSlow_when_slowCallDurationThresholdNotConfigured() {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(1.0)
                .withSlowCallRateThreshold(0.5)
                .withClock(clock));

        circuitBreaker.outcome(() -> {
            clock.advance(Duration.ofSeconds(10));
            return "slow but unmeasured";
        });
        circuitBreaker.outcome(() -> {
            clock.advance(Duration.ofSeconds(10));
            return "slow but unmeasured";
        });

        assertThat(circuitBreaker.call(() -> "still closed")).isEqualTo("still closed");
    }

    @Test
    void should_rejectCallsImmediately_when_circuitIsOpen() {
        var circuitBreaker = openedCircuitBreaker(new ManualClock());
        var executed = new AtomicInteger(0);

        var outcome = circuitBreaker.outcome(() -> {
            executed.incrementAndGet();
            return "rejected";
        });

        assertThat(executed.get()).isZero();
        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOf(CircuitBreakerOpenException.class));
    }

    @Test
    void should_includeNameInExceptionMessage_when_circuitIsOpen() {
        var circuitBreaker = openedCircuitBreaker(new ManualClock(), "payments");

        var exception = assertThrows(CircuitBreakerOpenException.class, () ->
            circuitBreaker.call(() -> "rejected"));
        assertThat(exception).hasMessageContaining("payments");
    }

    @Test
    void should_transitionToHalfOpen_when_waitDurationElapses() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);

        clock.advance(WAIT_DURATION);

        assertThat(circuitBreaker.call(() -> "test call")).isEqualTo("test call");
    }

    @Test
    void should_closeCircuit_when_allHalfOpenTestCallsSucceed() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);

        clock.advance(WAIT_DURATION);
        circuitBreaker.call(() -> "test call 1");
        circuitBreaker.call(() -> "test call 2");
        circuitBreaker.call(() -> "test call 3");

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Closed.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Closed.class, closed ->
                        assertThat(closed.successfulTestCalls()).isEqualTo(3));
    }

    @Test
    void should_reopenCircuit_when_everyHalfOpenTestCallIsSlow() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(2)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD));
        openCircuit(circuitBreaker);
        circuitBreaker.events().subscribe(events::add);
        clock.advance(WAIT_DURATION);

        slowCall(circuitBreaker, clock);
        assertHalfOpen(circuitBreaker, 1, 1);
        slowCall(circuitBreaker, clock);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
        assertThat(events)
                .noneMatch(CircuitBreakerEvent.Closed.class::isInstance)
                .filteredOn(CircuitBreakerEvent.Opened.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Opened.class, opened ->
                        assertThat(opened.reason()).isEqualTo(CircuitBreakerEvent.Reason.SLOW_CALL_RATE_EXCEEDED));
    }

    @ParameterizedTest
    @CsvSource({"0.5, true", "0.6, false"})
    void should_compareSlowTestCallsWithTheThreshold_when_halfOfThemAreSlow(double threshold, boolean reopens) {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(2)
                .withSlowCallRateThreshold(threshold)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD));
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);

        slowCall(circuitBreaker, clock);
        circuitBreaker.call(() -> "fast");

        assertThat(circuitBreaker.state())
                .isInstanceOf(reopens ? CircuitState.Open.class : CircuitState.Closed.class);
    }

    @Test
    void should_forgetSlowTestCalls_when_circuitIsHalfOpenAgain() {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD));
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);
        slowCall(circuitBreaker, clock);
        clock.advance(WAIT_DURATION);

        circuitBreaker.call(() -> "fast");

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    private static void slowCall(CircuitBreaker circuitBreaker, ManualClock clock) {
        circuitBreaker.call(() -> {
            clock.advance(SLOW_THRESHOLD.plusMillis(1));
            return "slow";
        });
    }

    @Test
    void should_reopenCircuit_when_halfOpenTestCallFails() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);
        clock.advance(WAIT_DURATION);

        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        var executed = new AtomicInteger(0);
        assertThrows(CircuitBreakerOpenException.class, () -> circuitBreaker.call(() -> {
            executed.incrementAndGet();
            return "rejected again";
        }));
        assertThat(executed.get()).isZero();
    }

    @Test
    void should_limitTestCalls_when_moreArriveThanPermittedInHalfOpen() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withPermittedCallsInHalfOpenState(1)
                .withClock(clock));
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        clock.advance(WAIT_DURATION);

        var insideOperation = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);
        var holderOutcome = new AtomicReference<Outcome<String>>();
        var holder = Thread.ofVirtual().start(() -> holderOutcome.set(circuitBreaker.outcome(() -> {
            insideOperation.countDown();
            awaitQuietly(releaseHolder);
            return "half-open test call";
        })));
        assertThat(insideOperation.await(5, TimeUnit.SECONDS)).isTrue();

        var extraExecuted = new AtomicInteger(0);
        var extraOutcome = circuitBreaker.outcome(() -> {
            extraExecuted.incrementAndGet();
            return "should not run";
        });

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));

        assertThat(extraExecuted.get()).isZero();
        assertThat(extraOutcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOf(CircuitBreakerOpenException.class));
        assertThat(holderOutcome.get())
                .isInstanceOfSatisfying(Outcome.Success.class, s ->
                        assertThat(s.value()).isEqualTo("half-open test call"));
    }

    @Test
    void should_rethrowOriginalException_when_operationFails() {
        var circuitBreaker = CircuitBreaker.of("test");
        var boom = new IllegalStateException("boom");

        var exception = assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(() -> {
                throw boom;
            }));
        assertThat(exception).isSameAs(boom);
    }

    @Test
    void should_returnFailureWithCircuitBreakerOpenException_when_usingOutcomeMethod() {
        var circuitBreaker = openedCircuitBreaker(new ManualClock());

        var outcome = circuitBreaker.outcome(() -> "rejected");

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOf(CircuitBreakerOpenException.class));
    }

    @Test
    void should_notRecordAsFailure_when_exceptionTypeIsIgnored() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withIgnoreOn(List.of(IllegalStateException.class)));

        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));
        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        // Both calls were ignored for rate purposes even though the window is now full.
        assertThat(circuitBreaker.call(() -> "still closed")).isEqualTo("still closed");
    }

    @Test
    void should_openCircuit_when_operationThrowsErrorThatNoListCovers() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withRecordOn(List.of(IOException.class))
                .withIgnoreOn(List.of(Exception.class)));
        var error = new AssertionError("boom");

        for (int i = 0; i < 2; i++) {
            var thrown = assertThrows(AssertionError.class, () -> circuitBreaker.call(() -> {
                throw error;
            }));
            assertThat(thrown).isSameAs(error);
        }

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_onlyCountConfiguredTypes_when_recordOnConfigured() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withRecordOn(List.of(IllegalStateException.class)));

        // Not in recordOn: rethrown to the caller, but not counted against the window.
        assertThrows(IllegalArgumentException.class, () ->
            circuitBreaker.call(() -> {
                throw new IllegalArgumentException("wrong type");
            }));
        assertThrows(IllegalArgumentException.class, () ->
            circuitBreaker.call(() -> {
                throw new IllegalArgumentException("wrong type");
            }));

        // Window is full of non-counted entries; one matching failure now tips the 50% rate.
        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        assertThrows(CircuitBreakerOpenException.class, () ->
            circuitBreaker.call(() -> "rejected"));
    }

    @ParameterizedTest
    @MethodSource("failuresOfInnerPatterns")
    void should_openCircuit_when_recordOnDoesNotListTheFailureOfAnInnerPattern(RuntimeException failure) {
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withSlidingWindowSize(2)
                .withRecordOn(List.of(IOException.class)));

        for (int i = 0; i < 2; i++) {
            circuitBreaker.outcome(() -> {
                throw failure;
            });
        }

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @ParameterizedTest
    @MethodSource("failuresOfInnerPatterns")
    void should_reopenCircuit_when_recordOnDoesNotListTheFailureOfATestCall(RuntimeException failure) {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withRecordOn(List.of(IllegalStateException.class))));
        clock.advance(WAIT_DURATION);

        circuitBreaker.outcome(() -> {
            throw failure;
        });

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @ParameterizedTest
    @MethodSource("failuresOfInnerPatterns")
    void should_notRecordCall_when_ignoreOnListsTheFailureOfAnInnerPattern(RuntimeException failure) {
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withRecordOn(List.of(IOException.class))
                .withIgnoreOn(List.of(failure.getClass())));
        circuitBreaker.events().subscribe(events::add);

        circuitBreaker.outcome(() -> {
            throw failure;
        });

        assertThat(events).isEmpty();
    }

    private static List<RuntimeException> failuresOfInnerPatterns() {
        return List.of(
                new ResilientTimeoutException("inner", Duration.ofSeconds(1)),
                CircuitBreakerOpenException.forHalfOpenState("inner"));
    }

    @Test
    void should_ignoreOnTakePrecedence_when_typeMatchesBothRecordOnAndIgnoreOn() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withRecordOn(List.of(IllegalStateException.class))
                .withIgnoreOn(List.of(IllegalStateException.class)));

        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));
        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        assertThat(circuitBreaker.call(() -> "still closed")).isEqualTo("still closed");
    }

    @Test
    void should_recordAsFailure_when_recordOnResultMatches() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withRecordOnResult(String.class, "bad"::equals));

        assertThat(circuitBreaker.call(() -> "bad")).isEqualTo("bad");
        assertThat(circuitBreaker.call(() -> "bad")).isEqualTo("bad");

        assertThrows(CircuitBreakerOpenException.class, () ->
            circuitBreaker.call(() -> "rejected"));
    }

    @Test
    void should_countFailuresTogether_when_sharedAcrossResultTypes() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(1.0));

        Outcome<String> text = circuitBreaker.outcome(() -> {
            throw new IllegalStateException("text failed");
        });
        Outcome<Integer> number = circuitBreaker.outcome(() -> {
            throw new IllegalStateException("number failed");
        });

        assertThat(text).isInstanceOf(Outcome.Failure.class);
        assertThat(number).isInstanceOf(Outcome.Failure.class);
        assertThrows(CircuitBreakerOpenException.class, () -> circuitBreaker.call(() -> "rejected"));
        assertThrows(CircuitBreakerOpenException.class, () -> circuitBreaker.call(() -> 1));
    }

    @Test
    void should_open_when_recordOnResultTypeIsPrimitive() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withRecordOnResult(int.class, status -> status >= 500));

        circuitBreaker.call(() -> 200);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
        circuitBreaker.call(() -> 503);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_recordAsSuccess_when_resultIsNotOfRecordOnResultType() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withFailureRateThreshold(1.0)
                .withRecordOnResult(String.class, result -> true));

        Integer number = circuitBreaker.call(() -> 1);
        String missing = circuitBreaker.call(() -> null);
        String text = circuitBreaker.call(() -> "bad");

        assertThat(number).isEqualTo(1);
        assertThat(missing).isNull();
        assertThat(text).isEqualTo("bad");
        assertThrows(CircuitBreakerOpenException.class, () -> circuitBreaker.call(() -> 1));
    }

    @Test
    void should_returnSuccess_when_recordOnResultThrows() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withRecordOnResult(String.class, result -> {
                    throw new RuntimeException("boom");
                }));

        var outcome = circuitBreaker.outcome(() -> "ok");

        assertThat(outcome).isEqualTo(new Outcome.Success<>("ok"));
    }

    @Test
    void should_notOpenCircuit_when_recordOnResultThrowsOnEverySuccess() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withRecordOnResult(String.class, result -> {
                    throw new RuntimeException("boom");
                }));

        assertThat(circuitBreaker.call(() -> "ok")).isEqualTo("ok");
        assertThat(circuitBreaker.call(() -> "ok")).isEqualTo("ok");

        // A throwing recordOnResult is treated as "false" (not a failure), so the circuit stays Closed.
        assertThat(circuitBreaker.call(() -> "ok")).isEqualTo("ok");
    }

    @Test
    void should_emitCallRecordedEvent_when_callSucceeds() {
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test");
        circuitBreaker.events().subscribe(events::add);

        circuitBreaker.call(() -> "done");

        assertThat(events)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.CallRecorded.class, recorded -> {
                    assertThat(recorded.name()).isEqualTo("test");
                    assertThat(recorded.successful()).isTrue();
                    assertThat(recorded.failureRate()).isZero();
                });
    }

    @Test
    void should_emitOpenedEvent_when_failureRateThresholdExceeded() {
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5));
        circuitBreaker.events().subscribe(events::add);

        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Opened.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Opened.class, opened -> {
                    assertThat(opened.name()).isEqualTo("test");
                    assertThat(opened.reason()).isEqualTo(CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
                });
    }

    @Test
    void should_emitOpenedEvent_when_slowCallRateThresholdExceeded() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(1.0)
                .withSlowCallRateThreshold(0.5)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD)
                .withClock(clock));
        circuitBreaker.events().subscribe(events::add);

        circuitBreaker.outcome(() -> {
            clock.advance(SLOW_THRESHOLD.plusMillis(50));
            return "slow";
        });
        circuitBreaker.outcome(() -> "fast");

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Opened.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Opened.class, opened ->
                        assertThat(opened.reason()).isEqualTo(CircuitBreakerEvent.Reason.SLOW_CALL_RATE_EXCEEDED));
    }

    @Test
    void should_emitHalfOpenedEvent_when_waitDurationElapses() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);

        clock.advance(WAIT_DURATION);
        circuitBreaker.call(() -> "test call");

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.HalfOpened.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.HalfOpened.class, halfOpened ->
                        assertThat(halfOpened.name()).isEqualTo("test"));
    }

    @Test
    void should_emitOpenedEvent_when_halfOpenTestCallFails() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);

        assertThrows(IllegalStateException.class, () ->
            circuitBreaker.call(CircuitBreakerPatternTest::boom));

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Opened.class::isInstance)
                .hasSize(2); // once for the initial rate breach, once for the failed test call
    }

    @Test
    void should_emitRejectedEventWithOpenPhase_when_callRejectedWhileOpen() {
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock()));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);

        circuitBreaker.outcome(() -> "rejected");

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Rejected.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Rejected.class, rejected -> {
                    assertThat(rejected.name()).isEqualTo("test");
                    assertThat(rejected.phase()).isEqualTo(CircuitBreakerEvent.RejectingPhase.OPEN);
                });
    }

    @Test
    void should_emitRejectedEventWithHalfOpenPhase_when_noPermitsLeftInHalfOpen() throws Exception {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withPermittedCallsInHalfOpenState(1)
                .withClock(clock));
        circuitBreaker.events().subscribe(events::add);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        clock.advance(WAIT_DURATION);

        var insideOperation = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> circuitBreaker.outcome(() -> {
            insideOperation.countDown();
            awaitQuietly(releaseHolder);
            return "half-open test call";
        }));
        assertThat(insideOperation.await(5, TimeUnit.SECONDS)).isTrue();

        circuitBreaker.outcome(() -> "should not run");

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.Rejected.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.Rejected.class, rejected ->
                        assertThat(rejected.phase()).isEqualTo(CircuitBreakerEvent.RejectingPhase.HALF_OPEN));
    }

    @Test
    void should_notEmitRejectedEvent_when_callProceedsToHalfOpenTestCall() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);

        clock.advance(WAIT_DURATION);
        circuitBreaker.call(() -> "test call");

        assertThat(events).noneMatch(CircuitBreakerEvent.Rejected.class::isInstance);
    }

    @Test
    void should_returnOperationResult_when_listenerThrowsException() {
        var circuitBreaker = CircuitBreaker.of("test");
        circuitBreaker.events().subscribe(event -> {
            throw new IllegalStateException("listener boom");
        });

        assertThat(circuitBreaker.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_resolveHalfOpenPermitAndReopenCircuit_when_testCallThrowsError() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);
        clock.advance(WAIT_DURATION);

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> {
            throw new TestError();
        }));

        // The permit consumed by the Error's test call was resolved instead of leaking: the
        // circuit reopens, exactly as it would for a normal failed test call.
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_reopenCircuit_when_testCallThrowsThrowableThatIsNotAnException() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);
        var boom = new Throwable("boom");
        clock.advance(WAIT_DURATION);

        var thrown = assertThrows(Throwable.class, () -> circuitBreaker.call(() -> {
            throw Failures.<RuntimeException>rethrow(boom);
        }));

        assertThat(thrown).isSameAs(boom);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_useSameInstantForEventAndState_when_circuitOpens() {
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);

        var opened = events.stream()
                .filter(CircuitBreakerEvent.Opened.class::isInstance)
                .map(CircuitBreakerEvent.Opened.class::cast)
                .findFirst().orElseThrow();

        assertThat(circuitBreaker.state())
                .isInstanceOfSatisfying(CircuitState.Open.class, open ->
                        assertThat(opened.timestamp()).isEqualTo(open.openedAt()));
    }

    @Test
    void should_recordSuccessfulCallOnce_when_listenerThrowsErrorOnCallRecorded() {
        var throwOnce = new AtomicInteger(1);
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.CallRecorded && throwOnce.getAndDecrement() > 0) {
                throw new TestError();
            }
        });

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> "done"));
        circuitBreaker.outcome(() -> "done");

        // Window holds two successes: the first call was not recorded again as a failure.
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_resolveHalfOpenPermitAndClose_when_listenerThrowsErrorOnCallRecorded() {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.CallRecorded recorded && recorded.successful()) {
                throw new TestError();
            }
        });
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> "done"));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_openCircuit_when_listenerThrowsErrorOnCallRecordedThatMeetsThreshold() {
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock()));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.CallRecorded) {
                throw new TestError();
            }
        });

        assertThrows(TestError.class, () -> circuitBreaker.outcome(CircuitBreakerPatternTest::boom));
        assertThrows(TestError.class, () -> circuitBreaker.outcome(CircuitBreakerPatternTest::boom));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_recordCallAsSuccessful_when_recordOnResultThrowsError() {
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withRecordOnResult(String.class, result -> {
                    throw new TestError();
                }));
        circuitBreaker.events().subscribe(events::add);

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> "done"));

        assertThat(events)
                .filteredOn(CircuitBreakerEvent.CallRecorded.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(CircuitBreakerEvent.CallRecorded.class,
                        recorded -> assertThat(recorded.successful()).isTrue());
    }

    @Test
    void should_resolveHalfOpenPermitAndClose_when_recordOnResultThrowsError() {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withRecordOnResult(String.class, result -> {
                    throw new TestError();
                })));
        clock.advance(WAIT_DURATION);

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> "done"));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_resolveHalfOpenPermitAndClose_when_recordOnResultThrowsThrowableThatIsNotAnException() {
        var clock = new ManualClock();
        var boom = new Throwable("boom");
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withRecordOnResult(String.class, result -> {
                    throw Failures.<RuntimeException>rethrow(boom);
                })));
        clock.advance(WAIT_DURATION);

        var thrown = assertThrows(Throwable.class, () -> circuitBreaker.call(() -> "done"));

        assertThat(thrown).isSameAs(boom);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_countErrorTowardFailureRate_when_thrownWhileClosed() {
        // An Error is never wrapped into Outcome, but it is still recorded into the sliding
        // window as a failed call. This
        // applies beyond HalfOpen permit bookkeeping alone — it also feeds the Closed-state
        // window and can open the circuit, exactly like any other recorded failure.
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5));

        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> {
            throw new TestError();
        }));
        assertThrows(TestError.class, () -> circuitBreaker.outcome(() -> {
            throw new TestError();
        }));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_reportStaleFailureRate_when_halfOpenTestCallSucceedsRightAfterClosedPeriodFailures() {
        // Characterizes current, undecided behavior: the sliding window is not reset on
        // Open -> HalfOpen (only on the transition to Closed), so a HalfOpen test call's
        // CallRecorded event reports a failureRate still dominated by the Closed-period
        // data that tripped the circuit open, not just the HalfOpen test calls themselves.
        // This is intentionally unspecified and may change.
        var clock = new ManualClock();
        var events = new ArrayList<CircuitBreakerEvent>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock));
        circuitBreaker.events().subscribe(events::add);
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);

        circuitBreaker.call(() -> "half-open test call");

        var recorded = events.stream()
                .filter(CircuitBreakerEvent.CallRecorded.class::isInstance)
                .map(CircuitBreakerEvent.CallRecorded.class::cast)
                .toList();
        assertThat(recorded).last().satisfies(last -> {
            assertThat(last.successful()).isTrue();
            assertThat(last.failureRate())
                    .as("stale: one slot of the size-2 window still carries a Closed-period "
                            + "failure that tripped the circuit, not just this HalfOpen test call")
                    .isEqualTo(0.5);
        });
    }

    @Test
    void should_throwNullPointerException_when_listenerIsNull() {
        assertThatNullPointerException()
            .isThrownBy(() ->
                CircuitBreaker.of("test").events().subscribe(null));
    }

    @Test
    void should_reportCircuitBreakerKind_when_patternKindQueried() {
        assertThat(CircuitBreaker.of("test").patternKind()).isEqualTo(PatternKind.CIRCUIT_BREAKER);
        assertThat(CircuitBreaker.of("test").patternName()).isEqualTo("circuit-breaker");
    }

    @Test
    void should_keepStateSeparate_when_twoInstancesShareConfiguration() {
        var original = openedCircuitBreaker(new ManualClock());

        var other = CircuitBreaker.of("test", original.config());

        assertThat(other.call(() -> "independent")).isEqualTo("independent");
        assertThrows(CircuitBreakerOpenException.class, () ->
            original.call(() -> "still open"));
    }

    @Test
    void should_rejectInvalidConfiguration_when_constructed() {
        assertThrows(NullPointerException.class, () ->
            CircuitBreaker.of(null));

        var config = CircuitBreakerConfig.defaults();
        assertThrows(IllegalArgumentException.class, () ->
            config.withFailureRateThreshold(0.0));
        assertThrows(IllegalArgumentException.class, () ->
            config.withFailureRateThreshold(1.1));
        assertThrows(IllegalArgumentException.class, () ->
            config.withSlowCallRateThreshold(0.0));
        assertThrows(IllegalArgumentException.class, () ->
            config.withSlowCallRateThreshold(1.1));
        assertThrows(IllegalArgumentException.class, () ->
            config.withSlidingWindowSize(0));
        assertThrows(IllegalArgumentException.class, () ->
            config.withPermittedCallsInHalfOpenState(0));

        assertThrows(NullPointerException.class, () ->
            config.withWaitDurationInOpenState(null));
        assertThrows(NullPointerException.class, () ->
            config.withRecordOn(null));
        assertThrows(NullPointerException.class, () ->
            config.withIgnoreOn(null));
        assertThrows(NullPointerException.class, () ->
            config.withRecordOnResult(null, result -> true));
        assertThrows(NullPointerException.class, () ->
            config.withRecordOnResult(String.class, null));
        assertThrows(NullPointerException.class, () ->
            config.withClock(null));
    }

    @Test
    void should_throwIllegalArgumentException_when_waitDurationInOpenStateIsNegative() {
        var config = CircuitBreakerConfig.defaults();

        assertThatIllegalArgumentException()
            .isThrownBy(() -> config.withWaitDurationInOpenState(Duration.ofMillis(-1)));
    }

    @Test
    void should_throwIllegalArgumentException_when_slowCallDurationThresholdIsNegative() {
        var config = CircuitBreakerConfig.defaults();

        assertThatIllegalArgumentException()
            .isThrownBy(() -> config.withSlowCallDurationThreshold(Duration.ofMillis(-1)));
    }

    @Test
    void should_throwNullPointerException_when_slowCallDurationThresholdIsNull() {
        var config = CircuitBreakerConfig.defaults();

        assertThatNullPointerException()
            .isThrownBy(() -> config.withSlowCallDurationThreshold(null));
    }

    @Test
    void should_acceptZeroDurations_when_configured() {
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
            .withWaitDurationInOpenState(Duration.ZERO)
            .withSlowCallDurationThreshold(Duration.ZERO));

        assertThat(circuitBreaker.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_throwIllegalArgumentException_when_openStateHasNegativeRemainingWait() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> new CircuitState.Open(Instant.now(), Duration.ofMillis(-1)));
    }

    @Test
    void should_reportClosedState_when_noCallsHaveBeenRecorded() {
        var circuitBreaker = CircuitBreaker.of("test");

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_reportOpenStateWithDecreasingRemainingWait_when_circuitIsOpen() {
        var clock = new ManualClock();
        var openedAt = clock.instant();
        var circuitBreaker = openedCircuitBreaker(clock);

        assertThat(circuitBreaker.state())
                .isInstanceOfSatisfying(CircuitState.Open.class, open -> {
                    assertThat(open.openedAt()).isEqualTo(openedAt);
                    assertThat(open.remainingWait()).isEqualTo(WAIT_DURATION);
                });

        clock.advance(WAIT_DURATION.dividedBy(2));

        assertThat(circuitBreaker.state())
                .isInstanceOfSatisfying(CircuitState.Open.class, open ->
                        assertThat(open.remainingWait()).isEqualTo(WAIT_DURATION.dividedBy(2)));
    }

    @Test
    void should_allowTestCall_when_systemTimeJumpsBackwardsWhileOpen() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);

        clock.jumpBackwards(Duration.ofHours(1));
        clock.advance(WAIT_DURATION);

        assertThat(circuitBreaker.call(() -> "test call")).isEqualTo("test call");
    }

    @Test
    void should_reportHalfOpenState_when_waitDurationElapsesBeforeNextCall() {
        var clock = new ManualClock();
        var circuitBreaker = openedCircuitBreaker(clock);
        clock.advance(WAIT_DURATION);

        circuitBreaker.call(() -> "test call");

        assertHalfOpen(circuitBreaker, 1, 1);
    }

    @Test
    void should_carryNameOpenSinceAndRemainingWait_when_rejectedWhileOpen() {
        var clock = new ManualClock();
        var openedAt = clock.instant();
        var circuitBreaker = openedCircuitBreaker(clock, "payments");
        clock.advance(WAIT_DURATION.dividedBy(2));

        var outcome = circuitBreaker.outcome(() -> "rejected");

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOfSatisfying(CircuitBreakerOpenException.class, ex -> {
                            assertThat(ex.name()).isEqualTo("payments");
                            assertThat(ex.openSince()).contains(openedAt);
                            assertThat(ex.remainingWait()).contains(WAIT_DURATION.dividedBy(2));
                        }));
    }

    @Test
    void should_carryNameButNoOpenSinceOrRemainingWait_when_rejectedWhileHalfOpenPermitsExhausted()
            throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("halfopen-test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withPermittedCallsInHalfOpenState(1)
                .withClock(clock));
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        clock.advance(WAIT_DURATION);

        var insideOperation = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> circuitBreaker.outcome(() -> {
            insideOperation.countDown();
            awaitQuietly(releaseHolder);
            return "half-open test call";
        }));
        assertThat(insideOperation.await(5, TimeUnit.SECONDS)).isTrue();

        var extraOutcome = circuitBreaker.outcome(() -> "should not run");

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));

        assertThat(extraOutcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOfSatisfying(CircuitBreakerOpenException.class, ex -> {
                            assertThat(ex.name()).isEqualTo("halfopen-test");
                            assertThat(ex.openSince()).isEmpty();
                            assertThat(ex.remainingWait()).isEmpty();
                        }));
    }

    @Test
    void should_admitAtLeastPermittedCalls_when_permitsExhaustedUnderContention() throws Exception {
        var clock = new ManualClock();
        final var permittedCalls = 3;
        var circuitBreaker = CircuitBreaker.of("contention-test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withPermittedCallsInHalfOpenState(permittedCalls)
                .withClock(clock));
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        clock.advance(WAIT_DURATION);

        // Spawn many threads trying to call simultaneously
        final var threadCount = 10;
        var allReady = new CountDownLatch(threadCount);
        var allDone = new CountDownLatch(threadCount);
        var outcomes = new AtomicReference<Outcome<String>[]>(new Outcome[threadCount]);
        var outcomesArray = outcomes.get();

        for (int i = 0; i < threadCount; i++) {
            final int index = i;
            Thread.ofVirtual().start(() -> {
                try {
                    allReady.countDown();
                    allReady.await(); // Synchronize all threads to maximize contention
                    outcomesArray[index] = circuitBreaker.outcome(() -> "test-" + index);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    outcomesArray[index] = new Outcome.Failure<>(new IllegalStateException("interrupted", e));
                } finally {
                    allDone.countDown();
                }
            });
        }

        assertThat(allDone.await(5, TimeUnit.SECONDS)).isTrue();

        // Count successes and failures
        var successCount = 0;
        var rejectedCount = 0;
        for (var outcome : outcomesArray) {
            if (outcome instanceof Outcome.Success<?>) {
                successCount++;
            } else if (outcome instanceof Outcome.Failure<?>(Throwable cause) &&
                    cause instanceof CircuitBreakerOpenException) {
                rejectedCount++;
            }
        }

        // The CAS-capped HalfOpen admission loop guarantees at least permittedCalls are admitted.
        // Stragglers that make their first admission check only after the circuit has already
        // closed race against unconditional Closed admission instead: there is no synchronization
        // barrier forcing them to be evaluated against the HalfOpen budget, so more than
        // permittedCalls can succeed under heavy contention. This is deliberate design, not a bug.
        assertThat(successCount).isGreaterThanOrEqualTo(permittedCalls);
        assertThat(successCount + rejectedCount).isEqualTo(threadCount);
    }

    @Test
    @DisplayName("rejects any HalfOpen admission that starts after a concurrent reopen, "
            + "across many high-contention rounds")
    void should_notAdmitStaleHalfOpenPermit_when_circuitReopensDuringInFlightAcquireUnderContention()
            throws Exception {
        final var threadCount = 2_000;
        final var permittedCalls = 50;
        final var rounds = 300;
        var graceNanos = Duration.ofMillis(10).toNanos();
        var lateAdmissions = 0L;

        for (var round = 0; round < rounds; round++) {
            var clock = new ManualClock();
            var openedCount = new AtomicInteger(0);
            var reopenedAtNanos = new AtomicLong(-1);
            var circuitBreaker = CircuitBreaker.of("stale-slot-test", CircuitBreakerConfig.defaults()
                    .withSlidingWindowSize(1)
                    .withFailureRateThreshold(0.5)
                    .withWaitDurationInOpenState(WAIT_DURATION)
                    .withPermittedCallsInHalfOpenState(permittedCalls)
                    .withRecordOnResult(String.class, result -> true)
                    .withClock(clock));
            circuitBreaker.events().subscribe(event -> {
                if (event instanceof CircuitBreakerEvent.Opened && openedCount.incrementAndGet() == 2) {
                    reopenedAtNanos.set(System.nanoTime());
                }
            });
            circuitBreaker.outcome(CircuitBreakerPatternTest::boom); // Closed -> Open
            clock.advance(WAIT_DURATION); // eligible for Open -> HalfOpen; clock never advances
                                           // again, so the reopened episode's deadline is never hit.

            var admissionNanos = new ConcurrentLinkedQueue<Long>();
            var allReady = new CountDownLatch(threadCount);
            var allDone = new CountDownLatch(threadCount);
            for (var i = 0; i < threadCount; i++) {
                Thread.ofVirtual().start(() -> {
                    try {
                        allReady.countDown();
                        allReady.await(); // Synchronize all threads to maximize contention
                        circuitBreaker.outcome(() -> {
                            admissionNanos.add(System.nanoTime());
                            return "boom"; // recordOnResult marks this as failed, reopening the circuit
                        });
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        allDone.countDown();
                    }
                });
            }

            assertThat(allDone.await(10, TimeUnit.SECONDS)).as("round %d: all threads finished", round).isTrue();
            var reopened = reopenedAtNanos.get();
            assertThat(reopened).as("round %d: the circuit must have reopened during the race", round).isPositive();

            lateAdmissions += admissionNanos.stream().filter(nanos -> nanos > reopened + graceNanos).count();
        }

        assertThat(lateAdmissions)
                .as("no HalfOpen test call may be admitted after the circuit has already reopened "
                        + "onto a new StateSlot, across %d contention rounds", rounds)
                .isZero();
    }

    @Test
    void should_notCloseCircuit_when_callAdmittedWhileClosedSucceedsDuringHalfOpen() throws Exception {
        // Arrange
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock).withPermittedCallsInHalfOpenState(1));
        var straggler = startBlockedCall(circuitBreaker, false);
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);
        var probe = startBlockedCall(circuitBreaker, false);

        // Act
        straggler.release();

        // Assert
        assertHalfOpen(circuitBreaker, 1, 0);
        probe.release();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_notReopenCircuit_when_callAdmittedWhileClosedFailsDuringHalfOpen() throws Exception {
        // Arrange
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock).withPermittedCallsInHalfOpenState(1));
        var straggler = startBlockedCall(circuitBreaker, true);
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);
        var probe = startBlockedCall(circuitBreaker, false);

        // Act
        straggler.release();

        // Assert
        assertHalfOpen(circuitBreaker, 1, 0);
        probe.release();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_keepNewGenerationWindowClean_when_staleCallFailsAfterCircuitClosedAgain() throws Exception {
        // Arrange
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock).withPermittedCallsInHalfOpenState(1));
        var straggler = startBlockedCall(circuitBreaker, true);
        openCircuit(circuitBreaker);
        clock.advance(WAIT_DURATION);
        circuitBreaker.outcome(() -> "probe");
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);

        // Act
        straggler.release();
        circuitBreaker.outcome(() -> "ok");

        // Assert: had the stale failure entered the window, failure + success would fill it at 50%
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_stillEmitCallRecorded_when_callOutlivesItsGeneration() throws Exception {
        // Arrange
        var clock = new ManualClock();
        var recorded = new AtomicInteger();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.CallRecorded) {
                recorded.incrementAndGet();
            }
        });
        var straggler = startBlockedCall(circuitBreaker, false);
        openCircuit(circuitBreaker);
        var recordedBeforeStraggler = recorded.get();

        // Act
        straggler.release();

        // Assert
        assertThat(recorded.get()).isEqualTo(recordedBeforeStraggler + 1);
    }

    @Test
    void should_notRecordNorOpenCircuit_when_exceptionIsIgnored() {
        // Arrange
        var recorded = new AtomicInteger();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withIgnoreOn(List.of(IllegalStateException.class)));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.CallRecorded) {
                recorded.incrementAndGet();
            }
        });

        // Act
        var first = circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        var second = circuitBreaker.outcome(CircuitBreakerPatternTest::boom);

        // Assert
        assertThat(first).isInstanceOfSatisfying(Outcome.Failure.class,
                f -> assertThat(f.cause()).isInstanceOf(IllegalStateException.class));
        assertThat(second).isInstanceOf(Outcome.Failure.class);
        assertThat(recorded.get()).isZero();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_notDiluteFailureRate_when_ignoredCallsInterleaveWithFailures() {
        // Arrange
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withIgnoreOn(List.of(IllegalArgumentException.class)));

        // Act
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(() -> {
            throw new IllegalArgumentException("ignored");
        });
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);

        // Assert: had the ignored call counted as a success, the window would be 1 failure out of 2
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_releaseHalfOpenPermitAndStayHalfOpen_when_testCallThrowsIgnoredException() {
        // Arrange
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withIgnoreOn(List.of(IllegalArgumentException.class))));
        clock.advance(WAIT_DURATION);

        // Act
        var ignored = circuitBreaker.outcome(() -> {
            throw new IllegalArgumentException("ignored");
        });

        // Assert
        assertThat(ignored).isInstanceOf(Outcome.Failure.class);
        assertHalfOpen(circuitBreaker, 0, 0);
        circuitBreaker.outcome(() -> "real test call");
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_notRecordCall_when_callerCancelsIt() {
        var events = new ArrayList<Object>();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withRecordOn(List.of(IllegalStateException.class)));
        circuitBreaker.events().subscribe(events::add);

        var first = cancelledCall(circuitBreaker);
        var second = cancelledCall(circuitBreaker);

        assertThat(first).isInstanceOf(Outcome.Failure.class);
        assertThat(second).isInstanceOf(Outcome.Failure.class);
        assertThat(events).isEmpty();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_releaseHalfOpenPermit_when_testCallIsCancelled() {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test",
                baseConfig(clock).withPermittedCallsInHalfOpenState(1)));
        clock.advance(WAIT_DURATION);

        cancelledCall(circuitBreaker);

        assertHalfOpen(circuitBreaker, 0, 0);
        circuitBreaker.outcome(() -> "real test call");
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_stayClosed_when_bulkheadRejectsCalls() {
        var circuitBreaker = baseCircuitBreaker(new ManualClock());

        circuitBreaker.outcome(CircuitBreakerPatternTest::bulkheadFull);
        circuitBreaker.outcome(CircuitBreakerPatternTest::bulkheadFull);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_stayClosed_when_rateLimiterRejectsCalls() {
        var circuitBreaker = baseCircuitBreaker(new ManualClock());

        circuitBreaker.outcome(CircuitBreakerPatternTest::rateLimited);
        circuitBreaker.outcome(CircuitBreakerPatternTest::rateLimited);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_stayClosed_when_aCustomPatternRejectsCalls() {
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withRecordOn(List.of(RuntimeException.class)));

        circuitBreaker.outcome(CircuitBreakerPatternTest::rejectedByCustomPattern);
        circuitBreaker.outcome(CircuitBreakerPatternTest::rejectedByCustomPattern);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
        assertThat(circuitBreaker.failureRate()).isZero();
    }

    @Test
    void should_open_when_anInnerCircuitIsOpen() {
        var circuitBreaker = baseCircuitBreaker(new ManualClock());
        var inner = openCircuit(baseCircuitBreaker(new ManualClock()));

        circuitBreaker.outcome(() -> inner.call(() -> "never"));
        circuitBreaker.outcome(() -> inner.call(() -> "never"));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_stayClosed_when_retryWrapsACapacityRejection() {
        var circuitBreaker = baseCircuitBreaker(new ManualClock());
        var retry = Retry.of("retry");

        circuitBreaker.outcome(() -> retry.call(CircuitBreakerPatternTest::bulkheadFull));
        circuitBreaker.outcome(() -> retry.call(CircuitBreakerPatternTest::bulkheadFull));

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_stayClosed_when_recordOnCoversACapacityRejection() {
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(new ManualClock())
                .withRecordOn(List.of(RuntimeException.class)));

        circuitBreaker.outcome(CircuitBreakerPatternTest::bulkheadFull);
        circuitBreaker.outcome(CircuitBreakerPatternTest::rateLimited);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_releaseHalfOpenPermit_when_testCallIsRejectedByBulkhead() {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)));
        clock.advance(WAIT_DURATION);

        circuitBreaker.outcome(CircuitBreakerPatternTest::bulkheadFull);

        assertHalfOpen(circuitBreaker, 0, 0);
    }

    @Test
    void should_reopenCircuit_when_halfOpenTestCallNeverReturns() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test",
                baseConfig(clock).withPermittedCallsInHalfOpenState(1)));
        clock.advance(WAIT_DURATION);
        var hung = startBlockedCall(circuitBreaker, false);
        clock.advance(Duration.ofSeconds(60));

        var rejected = circuitBreaker.outcome(() -> "rejected");

        assertThat(rejected).isInstanceOf(Outcome.Failure.class);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
        hung.release();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_stayHalfOpen_when_lastTestCallWasJustAdmitted() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test",
                baseConfig(clock).withPermittedCallsInHalfOpenState(1)));
        clock.advance(Duration.ofMinutes(5));
        var probe = startBlockedCall(circuitBreaker, false);

        circuitBreaker.outcome(() -> "rejected");

        assertHalfOpen(circuitBreaker, 1, 0);
        probe.release();
    }

    @Test
    void should_notExtendHalfOpenWait_when_callsAreRejected() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test",
                baseConfig(clock).withPermittedCallsInHalfOpenState(1)));
        clock.advance(WAIT_DURATION);
        var hung = startBlockedCall(circuitBreaker, false);

        clock.advance(Duration.ofSeconds(30));
        circuitBreaker.outcome(() -> "rejected");
        assertHalfOpen(circuitBreaker, 1, 0);
        clock.advance(Duration.ofSeconds(30));
        circuitBreaker.outcome(() -> "rejected");

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
        hung.release();
    }

    @Test
    void should_admitTestCall_when_halfOpenWaitElapsedButPermitsRemain() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test",
                baseConfig(clock).withPermittedCallsInHalfOpenState(2)));
        clock.advance(WAIT_DURATION);
        var hung = startBlockedCall(circuitBreaker, false);
        clock.advance(Duration.ofMinutes(10));

        var result = circuitBreaker.call(() -> "admitted");

        assertThat(result).isEqualTo("admitted");
        assertHalfOpen(circuitBreaker, 2, 1);
        hung.release();
    }

    @Test
    void should_useConfiguredHalfOpenWait_when_set() throws Exception {
        var clock = new ManualClock();
        var circuitBreaker = openCircuit(CircuitBreaker.of("test", baseConfig(clock)
                .withMaxWaitDurationInHalfOpenState(Duration.ofSeconds(5))
                .withPermittedCallsInHalfOpenState(1)));
        clock.advance(WAIT_DURATION);
        var hung = startBlockedCall(circuitBreaker, false);
        clock.advance(Duration.ofSeconds(5));

        circuitBreaker.outcome(() -> "rejected");

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
        hung.release();
    }

    @Test
    void should_rejectInvalidHalfOpenWait_when_configured() {
        var config = CircuitBreakerConfig.defaults();

        assertThatIllegalArgumentException()
            .isThrownBy(() -> config.withMaxWaitDurationInHalfOpenState(Duration.ZERO));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> config.withMaxWaitDurationInHalfOpenState(Duration.ofMillis(-1)));
        assertThatNullPointerException()
            .isThrownBy(() -> config.withMaxWaitDurationInHalfOpenState(null));
    }

    @Test
    void should_notReleaseNewGenerationPermit_when_staleCallThrowsIgnoredException() throws Exception {
        // Arrange
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", baseConfig(clock)
                .withPermittedCallsInHalfOpenState(1)
                .withIgnoreOn(List.of(IllegalStateException.class)));
        var straggler = startBlockedCall(circuitBreaker, true);
        circuitBreaker.outcome(() -> {
            throw new IllegalArgumentException("not ignored");
        });
        circuitBreaker.outcome(() -> {
            throw new IllegalArgumentException("not ignored");
        });
        clock.advance(WAIT_DURATION);
        var probe = startBlockedCall(circuitBreaker, false);

        // Act
        straggler.release();

        // Assert
        assertHalfOpen(circuitBreaker, 1, 0);
        probe.release();
    }

    @Test
    void should_onlyCountTheLastCalls_when_windowWrapsManyTimes() {
        var windowSize = 7;
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(windowSize)
                .withFailureRateThreshold(1.0));
        var random = new Random(42);
        var lastCalls = new ArrayDeque<Boolean>();

        for (int i = 0; i < 1_000; i++) {
            var fails = i % windowSize != 0 && random.nextBoolean();
            circuitBreaker.outcome(() -> fails ? boom() : "ok");
            lastCalls.addLast(fails);
            if (lastCalls.size() > windowSize) {
                lastCalls.removeFirst();
            }

            var failures = lastCalls.stream().filter(failed -> failed).count();
            assertThat(circuitBreaker.failureRate()).isEqualTo((double) failures / lastCalls.size());
        }
    }

    @Test
    void should_forgetSlowCalls_when_theyLeaveTheWindow() {
        var clock = new ManualClock();
        var circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(3)
                .withSlowCallDurationThreshold(SLOW_THRESHOLD)
                .withSlowCallRateThreshold(0.6)
                .withClock(clock));

        slowCall(circuitBreaker, clock);
        circuitBreaker.call(() -> "fast");
        circuitBreaker.call(() -> "fast");
        slowCall(circuitBreaker, clock);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);

        slowCall(circuitBreaker, clock);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_reportFailureRateOfTheWindow_when_queried() {
        var circuitBreaker = CircuitBreaker.of("test");
        assertThat(circuitBreaker.failureRate()).isZero();

        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(() -> "ok");

        assertThat(circuitBreaker.failureRate()).isEqualTo(0.5);
    }

    @Test
    void should_stopReceivingEvents_when_subscriptionClosedWhileInUse() {
        var circuitBreaker = CircuitBreaker.of("test");
        var received = new ArrayList<CircuitBreakerEvent>();
        var subscription = circuitBreaker.events().subscribe(received::add);
        circuitBreaker.call(() -> "seen");

        subscription.close();
        circuitBreaker.call(() -> "not seen");

        assertThat(received).hasSize(1);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    /**
     * Starts a call on a virtual thread that blocks inside the operation until {@link
     * BlockedCall#release()} and then either returns or throws, and returns once it is admitted
     * and running.
     */
    private static BlockedCall startBlockedCall(CircuitBreaker circuitBreaker, boolean failing)
            throws InterruptedException {
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = Thread.ofVirtual().start(() -> circuitBreaker.outcome(() -> {
            inside.countDown();
            awaitQuietly(release);
            if (failing) {
                throw new IllegalStateException("late failure");
            }
            return "late success";
        }));
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
        return new BlockedCall(release, thread);
    }

    private record BlockedCall(CountDownLatch gate, Thread thread) {
        void release() throws InterruptedException {
            gate.countDown();
            thread.join(Duration.ofSeconds(5));
        }
    }

    /**
     * A fresh, Closed CircuitBreaker configured with a window of size 2 and a 50% failure-rate
     * threshold, using the given clock. Apply further {@code withX} calls (e.g. a listener)
     * before opening it via {@link #openCircuit}, since each {@code withX} call returns an
     * independent instance starting back in the Closed state.
     */
    private static CircuitBreaker baseCircuitBreaker(ManualClock clock) {
        return CircuitBreaker.of("test", baseConfig(clock));
    }

    private static CircuitBreakerConfig baseConfig(ManualClock clock) {
        return CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withFailureRateThreshold(0.5)
                .withWaitDurationInOpenState(WAIT_DURATION)
                .withClock(clock);
    }

    /**
     * Trips the given CircuitBreaker Open via 2 failures, matching the window size and
     * failure-rate threshold set by {@link #baseCircuitBreaker}. Returns the same instance.
     */
    private static CircuitBreaker openCircuit(CircuitBreaker circuitBreaker) {
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        circuitBreaker.outcome(CircuitBreakerPatternTest::boom);
        return circuitBreaker;
    }

    private static CircuitBreaker openedCircuitBreaker(ManualClock clock) {
        return openCircuit(baseCircuitBreaker(clock));
    }

    private static CircuitBreaker openedCircuitBreaker(ManualClock clock, String name) {
        return openCircuit(CircuitBreaker.of(name, baseConfig(clock)));
    }

    private static void assertHalfOpen(CircuitBreaker circuitBreaker, int permitsIssued, int successes) {
        assertThat(circuitBreaker.state())
                .isInstanceOfSatisfying(CircuitState.HalfOpen.class, halfOpen -> {
                    assertThat(halfOpen.permitsIssued()).isEqualTo(permitsIssued);
                    assertThat(halfOpen.successfulTestCalls()).isEqualTo(successes);
                });
    }

    private static String boom() {
        throw new IllegalStateException("boom");
    }

    private static String bulkheadFull() {
        throw new BulkheadFullException("bulkhead", 1, Duration.ZERO);
    }

    private static String rateLimited() {
        throw new RateLimitExceededException("limiter", 1, Duration.ofSeconds(1), Duration.ZERO, Duration.ZERO);
    }

    private static String rejectedByCustomPattern() {
        throw new CustomRejection();
    }

    private static final class CustomRejection extends RejectedException {
        private CustomRejection() {
            super("custom", "rejected");
        }
    }

    private static final class TestError extends Error {}

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /**
     * Deterministic clock for tests: time only moves when advanced explicitly, so wait-duration
     * and slow-call assertions are exact and instant.
     */
    private static Outcome<Object> cancelledCall(CircuitBreaker circuitBreaker) {
        try {
            return circuitBreaker.outcome(() -> {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("cancelled");
            });
        } finally {
            Thread.interrupted();
        }
    }

    private static final class ManualClock implements Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        private long nanos;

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
            advance(duration);
        }

        synchronized void jumpBackwards(Duration duration) {
            now = now.minus(duration);
        }

        synchronized void advance(Duration duration) {
            now = now.plus(duration);
            nanos += duration.toNanos();
        }
    }
}

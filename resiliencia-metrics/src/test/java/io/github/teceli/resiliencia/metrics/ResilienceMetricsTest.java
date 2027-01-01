package io.github.teceli.resiliencia.metrics;

import io.github.teceli.resiliencia.compose.Policy;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.core.spi.Subscription;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterConfig;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class ResilienceMetricsTest {

    private static final Duration SHORT = Duration.ofMillis(20);

    private final RecordingSink sink = new RecordingSink();
    private final ResilienceMetrics metrics = new ResilienceMetrics(sink);

    @Test
    void should_countFailedAttemptsAndSuccess_when_retryRecovers() {
        var retry = Retry.of("orders", retryOnAnything());
        metrics.bind(retry);
        var attempts = new AtomicInteger();

        retry.call(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("down");
            }
            return "done";
        });

        assertThat(sink.counter("resilience.retry.failed_attempts", "name", "orders")).isEqualTo(2);
        assertThat(sink.counter("resilience.retry.succeeded", "name", "orders")).isEqualTo(1);
    }

    @Test
    void should_countExhausted_when_retryRunsOutOfAttempts() {
        var retry = Retry.of("orders", retryOnAnything());
        metrics.bind(retry);

        retry.outcome(() -> fail(new IllegalStateException("down")));

        assertThat(sink.counter("resilience.retry.failed_attempts", "name", "orders")).isEqualTo(3);
        assertThat(sink.counter("resilience.retry.exhausted", "name", "orders")).isEqualTo(1);
    }

    @Test
    void should_countNotRetryable_when_failureIsNotWorthRetrying() {
        var retry = Retry.of("orders");
        metrics.bind(retry);

        retry.outcome(() -> fail(new IllegalStateException("bad request")));

        assertThat(sink.counter("resilience.retry.not_retryable", "name", "orders")).isEqualTo(1);
    }

    @Test
    void should_countInterrupted_when_retryIsCancelled() {
        var retry = Retry.of("orders", retryOnAnything());
        metrics.bind(retry);

        retry.outcome(() -> fail(new InterruptedException("cancelled")));

        assertThat(Thread.interrupted()).isTrue();
        assertThat(sink.counter("resilience.retry.interrupted", "name", "orders")).isEqualTo(1);
    }

    @Test
    void should_timeSuccessAndCountFailure_when_operationFinishesBeforeTheTimeout() {
        var timeout = Timeout.of("orders", TimeoutConfig.of(Duration.ofSeconds(30)));
        metrics.bind(timeout);

        timeout.call(() -> "done");
        timeout.outcome(() -> fail(new IllegalStateException("down")));

        assertThat(sink.timer("resilience.timeout.duration", "name", "orders")).hasSize(1);
        assertThat(sink.counter("resilience.timeout.failed", "name", "orders")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"true, FAILED", "false, SUCCEEDED"})
    void should_countTimedOutAndAbandoned_when_timeoutExpires(boolean cancel, String outcome)
            throws InterruptedException {
        var timeout = Timeout.of("orders", TimeoutConfig.of(SHORT).withCancelOnTimeout(cancel));
        metrics.bind(timeout);
        var abandoned = new CountDownLatch(1);
        timeout.events().subscribe(event -> {
            if (event instanceof TimeoutEvent.AbandonedWorkerFailed
                    || event instanceof TimeoutEvent.AbandonedWorkerSucceeded) {
                abandoned.countDown();
            }
        });

        timeout.outcome(() -> {
            Thread.sleep(SHORT.multipliedBy(5));
            return "late";
        });

        assertThat(abandoned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(sink.counter("resilience.timeout.timed_out", "name", "orders")).isEqualTo(1);
        assertThat(sink.counter("resilience.timeout.abandoned", "name", "orders", "outcome", outcome)).isEqualTo(1);
    }

    @Test
    void should_recordTheWholeCycle_when_circuitOpensAndCloses() {
        var clock = new TestClock();
        var circuitBreaker = CircuitBreaker.of("orders", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(Duration.ofSeconds(10))
                .withClock(clock));
        metrics.bind(circuitBreaker);

        circuitBreaker.outcome(() -> fail(new IllegalStateException("down")));
        circuitBreaker.outcome(() -> fail(new IllegalStateException("down")));
        circuitBreaker.outcome(() -> "rejected");
        assertThat(sink.gauge("resilience.circuitbreaker.state", "name", "orders")).isEqualTo(1);
        assertThat(sink.gauge("resilience.circuitbreaker.failure_rate", "name", "orders")).isEqualTo(1.0);

        clock.advance(Duration.ofSeconds(11));
        circuitBreaker.call(() -> "recovered");

        assertThat(sink.gauge("resilience.circuitbreaker.state", "name", "orders")).isZero();
        assertThat(sink.counter("resilience.circuitbreaker.transitions",
                "name", "orders", "to", "OPEN", "reason", "FAILURE_RATE_EXCEEDED")).isEqualTo(1);
        assertThat(sink.counter("resilience.circuitbreaker.transitions",
                "name", "orders", "to", "HALF_OPEN", "reason", "NONE")).isEqualTo(1);
        assertThat(sink.counter("resilience.circuitbreaker.transitions",
                "name", "orders", "to", "CLOSED", "reason", "NONE")).isEqualTo(1);
        assertThat(sink.counter("resilience.circuitbreaker.closed_test_calls", "name", "orders")).isEqualTo(1);
        assertThat(sink.counter("resilience.circuitbreaker.rejected", "name", "orders", "phase", "OPEN"))
                .isEqualTo(1);
        assertThat(sink.timer("resilience.circuitbreaker.calls", "name", "orders", "outcome", "FAILED")).hasSize(2);
        assertThat(sink.timer("resilience.circuitbreaker.calls", "name", "orders", "outcome", "SUCCEEDED")).hasSize(1);
    }

    @Test
    void should_useTheSameTagsInEveryTransition_when_circuitOpensAndCloses() {
        var tagKeys = new ArrayList<Set<String>>();
        var recording = new RecordingSink() {
            @Override
            public void count(String metric, Map<String, String> tags, long amount) {
                if (metric.endsWith("transitions")) {
                    tagKeys.add(tags.keySet());
                }
            }
        };
        var clock = new TestClock();
        var circuitBreaker = CircuitBreaker.of("orders", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(Duration.ofSeconds(1))
                .withClock(clock));
        new ResilienceMetrics(recording).bind(circuitBreaker);

        circuitBreaker.outcome(() -> fail(new IllegalStateException("down")));
        clock.advance(Duration.ofSeconds(2));
        circuitBreaker.call(() -> "recovered");

        assertThat(tagKeys).hasSize(3).containsOnly(Set.of("name", "to", "reason"));
    }

    @Test
    void should_countCallsAndReadActiveCalls_when_bulkheadIsUsed() {
        var bulkhead = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(bulkhead);

        var activeDuringTheCall = bulkhead.call(() -> {
            bulkhead.outcome(() -> "rejected");
            return sink.gauge("resilience.bulkhead.active_calls", "name", "db");
        });

        assertThat(activeDuringTheCall).isEqualTo(1);
        assertThat(sink.gauge("resilience.bulkhead.active_calls", "name", "db")).isZero();
        assertThat(sink.counter("resilience.bulkhead.calls", "name", "db", "outcome", "PERMITTED")).isEqualTo(1);
        assertThat(sink.counter("resilience.bulkhead.calls", "name", "db", "outcome", "REJECTED")).isEqualTo(1);
    }

    @Test
    void should_reportRenewedPermits_when_rateLimiterIsIdle() {
        var clock = new TestClock();
        var rateLimiter = RateLimiter.of("quota", RateLimiterConfig.of(1, Duration.ofSeconds(1)).withClock(clock));
        metrics.bind(rateLimiter);
        assertThat(sink.gauge("resilience.ratelimiter.remaining_permits", "name", "quota")).isEqualTo(1);

        rateLimiter.call(() -> "done");
        rateLimiter.outcome(() -> "rejected");
        assertThat(sink.gauge("resilience.ratelimiter.remaining_permits", "name", "quota")).isZero();
        clock.advance(Duration.ofSeconds(2));

        assertThat(sink.gauge("resilience.ratelimiter.remaining_permits", "name", "quota")).isEqualTo(1);
        assertThat(sink.counter("resilience.ratelimiter.calls", "name", "quota", "outcome", "PERMITTED")).isEqualTo(1);
        assertThat(sink.counter("resilience.ratelimiter.calls", "name", "quota", "outcome", "REJECTED")).isEqualTo(1);
    }

    @Test
    void should_countOnlyWarnings_when_policyIsBound() {
        var retry = Retry.of("orders");
        var policy = Policy.compose(Timeout.of("total", TimeoutConfig.of(Duration.ofSeconds(1)))).and(retry);
        metrics.bind(policy);

        policy.call(() -> "done");

        assertThat(sink.counter("resilience.policy.validation_warnings", "outer", "TIMEOUT", "inner", "RETRY"))
                .isEqualTo(1);
        assertThat(sink.counter("resilience.retry.succeeded", "name", "orders")).isZero();
    }

    @ParameterizedTest
    @CsvSource({"java.io.FileNotFoundException, java.io.FileNotFoundException",
        "java.io.EOFException, java.io.IOException",
        "java.lang.IllegalStateException, other"})
    void should_tagTheMostSpecificAllowedCause_when_allowlistIsGiven(Class<? extends Exception> thrown, String cause)
            throws ReflectiveOperationException {
        var failure = thrown.getConstructor().newInstance();
        var withCause = new ResilienceMetrics(sink, Set.of(IOException.class, FileNotFoundException.class));
        var retry = Retry.of("orders", retryOnAnything().withMaxAttempts(1));
        withCause.bind(retry);

        retry.outcome(() -> fail(failure));

        assertThat(sink.counter("resilience.retry.exhausted", "name", "orders", "cause", cause)).isEqualTo(1);
    }

    @Test
    void should_countCausesSeparately_when_classesHaveTheSameSimpleName() {
        var withCause = new ResilienceMetrics(sink,
                Set.of(java.util.concurrent.TimeoutException.class, TimeoutException.class));
        var retry = Retry.of("orders", retryOnAnything().withMaxAttempts(1));
        withCause.bind(retry);

        retry.outcome(() -> fail(new java.util.concurrent.TimeoutException()));
        retry.outcome(() -> fail(new TimeoutException()));

        assertThat(sink.counter("resilience.retry.exhausted", "name", "orders",
                "cause", "java.util.concurrent.TimeoutException")).isEqualTo(1);
        assertThat(sink.counter("resilience.retry.exhausted", "name", "orders",
                "cause", TimeoutException.class.getName())).isEqualTo(1);
    }

    @Test
    void should_recordTheSecondMetricAndKeepTheCall_when_sinkFailsOnTheFirst() {
        var failing = new RecordingSink() {
            @Override
            public void count(String metric, Map<String, String> tags, long amount) {
                if (metric.endsWith("transitions")) {
                    throw new IllegalStateException("backend down");
                }
                super.count(metric, tags, amount);
            }
        };
        var clock = new TestClock();
        var circuitBreaker = CircuitBreaker.of("orders", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(Duration.ofSeconds(1))
                .withClock(clock));
        new ResilienceMetrics(failing).bind(circuitBreaker);

        circuitBreaker.outcome(() -> fail(new IllegalStateException("down")));
        clock.advance(Duration.ofSeconds(2));

        assertThat(circuitBreaker.call(() -> "recovered")).isEqualTo("recovered");
        assertThat(failing.counter("resilience.circuitbreaker.closed_test_calls", "name", "orders")).isEqualTo(1);
    }

    @Test
    void should_readTheInstanceBoundLast_when_twoHaveTheSameName() {
        var old = Bulkhead.of("db", BulkheadConfig.of(1));
        var replacement = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(old);
        metrics.bind(replacement);

        var active = replacement.call(() -> sink.gauge("resilience.bulkhead.active_calls", "name", "db"));

        assertThat(active).isEqualTo(1);
    }

    @Test
    void should_keepReadingTheReplacement_when_theOldInstanceIsClosed() {
        var old = Bulkhead.of("db", BulkheadConfig.of(1));
        var replacement = Bulkhead.of("db", BulkheadConfig.of(1));
        var oldBinding = metrics.bind(old);
        metrics.bind(replacement);

        oldBinding.close();
        oldBinding.close();
        old.call(() -> "not counted");
        var active = replacement.call(() -> sink.gauge("resilience.bulkhead.active_calls", "name", "db"));

        assertThat(active).isEqualTo(1);
        assertThat(sink.counter("resilience.bulkhead.calls", "name", "db", "outcome", "PERMITTED")).isEqualTo(1);
    }

    @Test
    void should_readTheOldInstanceAgain_when_theReplacementIsClosed() {
        var old = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(old);
        metrics.bind(Bulkhead.of("db", BulkheadConfig.of(1))).close();

        var active = old.call(() -> sink.gauge("resilience.bulkhead.active_calls", "name", "db"));

        assertThat(active).isEqualTo(1);
    }

    @Test
    void should_removeTheGaugesAndKeepTheCounters_when_bindingIsClosed() {
        var retry = Retry.of("orders");
        var timeout = Timeout.of("orders", TimeoutConfig.of(Duration.ofSeconds(30)));
        var circuitBreaker = CircuitBreaker.of("orders");
        var bulkhead = Bulkhead.of("orders", BulkheadConfig.of(1));
        var rateLimiter = RateLimiter.of("orders", RateLimiterConfig.of(5, Duration.ofSeconds(30)));
        var policy = Policy.useOptimumOrder(retry, timeout, circuitBreaker, bulkhead, rateLimiter);
        var bindings = List.of(metrics.bind(retry), metrics.bind(timeout), metrics.bind(circuitBreaker),
                metrics.bind(bulkhead), metrics.bind(rateLimiter), metrics.bind(policy));
        policy.call(() -> "counted");

        bindings.forEach(Subscription::close);
        policy.call(() -> "not counted");

        assertThat(sink.gaugeCount()).isZero();
        assertThat(sink.counter("resilience.retry.succeeded", "name", "orders")).isEqualTo(1);
        assertThat(sink.timer("resilience.timeout.duration", "name", "orders")).hasSize(1);
        assertThat(sink.timer("resilience.circuitbreaker.calls", "name", "orders", "outcome", "SUCCEEDED")).hasSize(1);
        assertThat(sink.counter("resilience.bulkhead.calls", "name", "orders", "outcome", "PERMITTED")).isEqualTo(1);
        assertThat(sink.counter("resilience.ratelimiter.calls", "name", "orders", "outcome", "PERMITTED"))
                .isEqualTo(1);
    }

    @Test
    void should_registerTheGaugeAgain_when_patternIsBoundAfterClosing() {
        var bulkhead = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(bulkhead).close();

        metrics.bind(bulkhead);

        assertThat(sink.gauge("resilience.bulkhead.active_calls", "name", "db")).isZero();
    }

    @Test
    void should_leaveRoomForNewGauges_when_bindingsAreClosed() {
        for (int i = 0; i < ResilienceMetrics.MAX_SERIES + 5; i++) {
            metrics.bind(Bulkhead.of("bulkhead-" + i, BulkheadConfig.of(1))).close();
        }

        metrics.bind(Bulkhead.of("last", BulkheadConfig.of(1)));

        assertThat(sink.gaugeCount()).isEqualTo(1);
    }

    @Test
    void should_keepOneGaugeWhileBound_when_bindingIsConcurrent() {
        var kept = Bulkhead.of("db", BulkheadConfig.of(1));
        metrics.bind(kept);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 500; i++) {
                executor.submit(() -> metrics.bind(Bulkhead.of("db", BulkheadConfig.of(1))).close());
            }
        }

        var active = kept.call(() -> sink.gauge("resilience.bulkhead.active_calls", "name", "db"));
        assertThat(active).isEqualTo(1);
    }

    @Test
    void should_keepCounting_when_sinkCannotRegisterOrRemoveGauges() {
        var failing = new RecordingSink() {
            @Override
            public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
                if (metric.endsWith("state")) {
                    throw new IllegalStateException("backend down");
                }
                return () -> {
                    throw new IllegalStateException("backend down");
                };
            }
        };
        var circuitBreaker = CircuitBreaker.of("orders");

        var binding = new ResilienceMetrics(failing).bind(circuitBreaker);
        circuitBreaker.call(() -> "counted");
        binding.close();
        circuitBreaker.call(() -> "not counted");

        assertThat(failing.timer("resilience.circuitbreaker.calls", "name", "orders", "outcome", "SUCCEEDED"))
                .hasSize(1);
    }

    @Test
    void should_keepTheCall_when_sinkUsesAnIncompatibleLibrary() {
        var incompatible = new MetricSink() {
            @Override
            public void count(String metric, Map<String, String> tags, long amount) {
                throw new NoSuchMethodError("count");
            }

            @Override
            public void time(String metric, Map<String, String> tags, Duration elapsed) {
                throw new NoClassDefFoundError("Timer");
            }

            @Override
            public Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value) {
                if (metric.endsWith("state")) {
                    throw new NoSuchMethodError("gauge");
                }
                return () -> {
                    throw new NoSuchMethodError("remove");
                };
            }
        };
        var circuitBreaker = CircuitBreaker.of("orders");
        var retry = Retry.of("orders");
        var incompatibleMetrics = new ResilienceMetrics(incompatible);
        var binding = incompatibleMetrics.bind(circuitBreaker);
        incompatibleMetrics.bind(retry);

        assertThat(circuitBreaker.call(() -> "timed")).isEqualTo("timed");
        assertThat(retry.call(() -> "counted")).isEqualTo("counted");
        assertThatNoException().isThrownBy(binding::close);
    }

    @Test
    void should_stopRegisteringGauges_when_thereAreTooManyNames() {
        for (int i = 0; i < ResilienceMetrics.MAX_SERIES + 5; i++) {
            metrics.bind(Bulkhead.of("bulkhead-" + i, BulkheadConfig.of(1)));
        }

        assertThat(sink.gaugeCount()).isEqualTo(ResilienceMetrics.MAX_SERIES);
    }

    @Test
    void should_dropNewSeriesAndKeepKnownOnes_when_thereAreTooManyNames() {
        var known = Retry.of("known");
        metrics.bind(known);
        known.call(() -> "done");
        for (int i = 0; i < ResilienceMetrics.MAX_SERIES + 5; i++) {
            var retry = Retry.of("retry-" + i);
            metrics.bind(retry);
            retry.call(() -> "done");
        }
        var timeout = Timeout.of("late", TimeoutConfig.of(Duration.ofSeconds(5)));
        metrics.bind(timeout);

        timeout.call(() -> "done");
        known.call(() -> "done");

        assertThat(sink.counterCount()).isEqualTo(ResilienceMetrics.MAX_SERIES);
        assertThat(sink.timer("resilience.timeout.duration", "name", "late")).isEmpty();
        assertThat(sink.counter("resilience.retry.succeeded", "name", "known")).isEqualTo(2);
    }

    @Test
    void should_countEveryCall_when_callsAreConcurrent() {
        var retry = Retry.of("orders");
        metrics.bind(retry);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                executor.submit(() -> retry.call(() -> "done"));
            }
        }

        assertThat(sink.counter("resilience.retry.succeeded", "name", "orders")).isEqualTo(200);
    }

    @Test
    void should_throwNullPointerException_when_argumentIsNull() {
        assertThatNullPointerException().isThrownBy(() -> new ResilienceMetrics(null));
        assertThatNullPointerException().isThrownBy(() -> new ResilienceMetrics(sink, null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((Retry) null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((Timeout) null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((CircuitBreaker) null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((Bulkhead) null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((RateLimiter) null));
        assertThatNullPointerException().isThrownBy(() -> metrics.bind((Policy) null));
    }

    private static RetryConfig retryOnAnything() {
        return RetryConfig.defaults().withInitialDelay(Duration.ZERO).withShouldRetry(e -> true);
    }

    private static String fail(Exception failure) throws Exception {
        throw failure;
    }

    private static final class TimeoutException extends Exception {}

    private static final class TestClock implements Clock {

        private long nanos;

        void advance(Duration duration) {
            nanos += duration.toNanos();
        }

        @Override
        public Instant instant() {
            return Instant.EPOCH.plusNanos(nanos);
        }

        @Override
        public long nanoTime() {
            return nanos;
        }

        @Override
        public void sleep(Duration duration) {
            advance(duration);
        }
    }
}

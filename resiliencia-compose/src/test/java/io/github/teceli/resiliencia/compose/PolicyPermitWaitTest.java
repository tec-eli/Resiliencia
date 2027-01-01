package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadEvent;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimitExceededException;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterConfig;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.retry.RetryEvent;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Timeout(30)
class PolicyPermitWaitTest {

    private static final Duration SHORT = Duration.ofMillis(50);
    private static final Duration LONG = Duration.ofMinutes(5);

    private final Bulkhead bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(LONG));
    private final List<ResilienceEvent> events = new CopyOnWriteArrayList<>();
    private final CountDownLatch bulkheadRejected = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicInteger runs = new AtomicInteger();
    private CompletableFuture<String> holder;

    @BeforeEach
    void subscribe() {
        bulkhead.events().subscribe(event -> {
            if (event instanceof BulkheadEvent.Rejected) {
                bulkheadRejected.countDown();
            }
        });
    }

    @AfterEach
    void release() {
        released.countDown();
    }

    @Test
    void should_keepCircuitClosed_when_timeoutExpiresWaitingForAPermit() throws Exception {
        fillBulkhead();
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var policy = Policy.useOptimumOrder(circuitBreaker, timeout(true), bulkhead);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
        assertThat(circuitBreaker.failureRate()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_endTheWaitAndNeverRun_when_timeoutExpiresWaitingForTheFirstPermit(boolean cancelOnTimeout)
            throws Exception {
        fillBulkhead();
        var timeout = timeout(cancelOnTimeout);
        timeout.events().subscribe(events::add);
        var policy = Policy.compose(timeout).and(bulkhead);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        awaitBulkheadRejection();
        releaseBulkhead();
        assertThat(bulkhead.call(() -> "next caller")).isEqualTo("next caller");
        assertThat(bulkhead.activeCalls()).isZero();
        assertThat(runs).hasValue(0);
        assertThat(events).singleElement().isInstanceOfSatisfying(TimeoutEvent.Failed.class,
                failed -> assertThat(failed.failure()).isInstanceOf(BulkheadFullException.class));
    }

    @Test
    void should_blameTheTimeoutInTheMessage_when_itEndsTheWaitForAPermit() throws Exception {
        fillBulkhead();
        var rateLimiter = spentRateLimiter(LONG);

        var fromBulkhead = Policy.compose(timeout(true)).and(bulkhead).outcome(runs::incrementAndGet);
        var fromRateLimiter = Policy.compose(timeout(true)).and(rateLimiter).outcome(runs::incrementAndGet);

        assertThat(List.of(fromBulkhead, fromRateLimiter)).allSatisfy(outcome ->
                assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                        assertThat(failure.cause())
                                .hasMessageContaining("before a timeout around it expired")
                                .hasMessageNotContaining("maximum wait")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_reportTheTimeout_when_anEarlierAttemptRan(boolean cancelOnTimeout) throws Exception {
        var timeout = timeout(cancelOnTimeout);
        timeout.events().subscribe(events::add);
        var retry = retryOnAnything();
        var firstAttemptFailed = new CountDownLatch(1);
        retry.events().subscribe(event -> {
            if (firstAttemptFailed.getCount() > 0) {
                firstAttemptFailed.countDown();
                fillBulkhead();
            }
        });
        var policy = Policy.compose(timeout).and(retry).and(bulkhead);

        var outcome = policy.outcome(() -> {
            runs.incrementAndGet();
            throw new IOException("down");
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
        awaitBulkheadRejection();
        assertThat(runs).hasValue(1);
        assertThat(events).first().isInstanceOf(TimeoutEvent.TimedOut.class);
    }

    @Test
    void should_reportTheRejection_when_theOuterOfTwoTimeoutsExpires() throws Exception {
        fillBulkhead();
        var inner = Timeout.of("inner", TimeoutConfig.of(LONG));
        var policy = Policy.compose(timeout(false)).and(inner).and(bulkhead);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        awaitBulkheadRejection();
        assertThat(runs).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_keepCircuitClosed_when_aTimeoutOutsideTheCircuitExpiresWaitingForAPermit(boolean cancelOnTimeout)
            throws Exception {
        fillBulkhead();
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var attempt = Timeout.of("attempt", TimeoutConfig.of(LONG));
        attempt.events().subscribe(events::add);
        var returned = new CountDownLatch(1);
        var policy = Policy.compose(timeout(cancelOnTimeout)).and(new SignalWhenDone(returned))
                .and(circuitBreaker).and(attempt).and(bulkhead);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
        assertThat(circuitBreaker.failureRate()).isZero();
        assertThat(runs).hasValue(0);
        assertThat(events).singleElement().isInstanceOfSatisfying(TimeoutEvent.Failed.class,
                failed -> assertThat(failed.failure()).isInstanceOf(BulkheadFullException.class));
    }

    @Test
    void should_openTheCircuit_when_aTimeoutOutsideItExpiresWhileTheOperationRuns() throws Exception {
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var returned = new CountDownLatch(1);
        var policy = Policy.compose(timeout(true)).and(new SignalWhenDone(returned))
                .and(circuitBreaker).and(Timeout.of("attempt", TimeoutConfig.of(LONG))).and(bulkhead);

        var outcome = policy.outcome(() -> {
            released.await();
            return "too slow";
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    @Test
    void should_reportTheTimeout_when_onlyTheOuterTimeoutSawAnAttemptRun() throws Exception {
        var inner = Timeout.of("inner", TimeoutConfig.of(LONG));
        var retry = retryOnAnything();
        var firstAttemptFailed = new CountDownLatch(1);
        retry.events().subscribe(event -> {
            if (firstAttemptFailed.getCount() > 0) {
                firstAttemptFailed.countDown();
                fillBulkhead();
            }
        });
        var policy = Policy.compose(timeout(true)).and(retry).and(inner).and(bulkhead);

        var outcome = policy.outcome(() -> {
            throw new IOException("down");
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
    }

    @Test
    void should_letTheOperationFinish_when_itWaitsForAnotherBulkheadWithoutCancellation() throws Exception {
        fillBulkhead();
        var finished = new CompletableFuture<String>();
        var outerBulkhead = Bulkhead.of("outer", BulkheadConfig.of(1));
        var policy = Policy.compose(timeout(false)).and(outerBulkhead);

        var outcome = policy.outcome(() -> finished.complete(bulkhead.call(() -> "cleaned up")));

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(finished).isNotDone();
        releaseBulkhead();
        assertThat(finished.get(5, TimeUnit.SECONDS)).isEqualTo("cleaned up");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_keepCircuitClosedAndNeverRun_when_timeoutExpiresWaitingForQuota(boolean cancelOnTimeout)
            throws Exception {
        var rateLimiter = spentRateLimiter(Duration.ofMillis(300));
        var rejected = new CountDownLatch(1);
        rateLimiter.events().subscribe(event -> rejected.countDown());
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var policy = Policy.compose(circuitBreaker).and(timeout(cancelOnTimeout)).and(rateLimiter);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, RateLimitExceededException.class);
        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(((RateLimitExceededException) failure.cause()).estimatedWait()).isPositive());
        assertThat(circuitBreaker.failureRate()).isZero();
        assertThat(rejected.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(rateLimiter.call(() -> "next window")).isEqualTo("next window");
        assertThat(runs).hasValue(0);
    }

    @Test
    void should_reportTheTimeout_when_anEarlierAttemptRanBeforeWaitingForQuota() {
        var rateLimiter = RateLimiter.of("limiter", RateLimiterConfig.of(1, LONG).withMaxWait(LONG));
        var policy = Policy.compose(timeout(true)).and(retryOnAnything()).and(rateLimiter);

        var outcome = policy.outcome(() -> {
            runs.incrementAndGet();
            throw new IOException("down");
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(runs).hasValue(1);
    }

    @Test
    void should_reportTheFullBulkhead_when_theRateLimiterOutsideItLetTheCallThrough() throws Exception {
        fillBulkhead();
        var rateLimiter = RateLimiter.of("limiter", RateLimiterConfig.of(5, LONG));
        var policy = Policy.compose(timeout(false)).and(rateLimiter).and(bulkhead);

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        awaitBulkheadRejection();
        assertThat(runs).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_reportTheTimeout_when_theOperationUsesABulkheadByHand(boolean cancelOnTimeout) throws Exception {
        fillBulkhead();
        var timeout = timeout(cancelOnTimeout);

        var outcome = timeout.outcome(() -> {
            runs.incrementAndGet();
            return bulkhead.call(() -> "never in time");
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(runs).hasValue(1);
    }

    @Test
    void should_reportTheTimeout_when_theOperationOfAPolicyUsesABulkheadByHand() throws Exception {
        fillBulkhead();
        var policy = Policy.compose(timeout(true)).and(CircuitBreaker.of("breaker"));

        var outcome = policy.outcome(() -> {
            runs.incrementAndGet();
            return bulkhead.call(() -> "never in time");
        });

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(runs).hasValue(1);
    }

    @Test
    void should_rejectAndKeepTheInterruption_when_timeoutInterruptsAWaitInsideTheOperation() throws Exception {
        fillBulkhead();
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var stillInterrupted = new CompletableFuture<Boolean>();

        var outcome = timeout(true).outcome(() -> circuitBreaker.call(() -> {
            try {
                return bulkhead.call(() -> "never in time");
            } finally {
                stillInterrupted.complete(Thread.currentThread().isInterrupted());
            }
        }));

        assertFailedWith(outcome, ResilientTimeoutException.class);
        awaitBulkheadRejection();
        assertThat(stillInterrupted.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(circuitBreaker.failureRate()).isZero();
    }

    @Test
    void should_startNoMoreAttempts_when_timeoutExpiresWithoutCancellation() throws Exception {
        var exhausted = new CountDownLatch(1);
        var retry = Retry.of("retry", RetryConfig.defaults().withMaxAttempts(1000).withInitialDelay(Duration.ZERO));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent.Exhausted) {
                exhausted.countDown();
            }
        });
        var policy = Policy.compose(timeout(false)).and(retry);

        var outcome = policy.outcome(() -> {
            runs.incrementAndGet();
            released.await();
            throw new IOException("down");
        });
        released.countDown();

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(exhausted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(runs).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_reportTheRejection_when_timeoutExpiresRightAfterTheWaitForAPermit(boolean cancelOnTimeout)
            throws Exception {
        var returned = new CountDownLatch(1);
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var timeout = timeout(cancelOnTimeout);
        timeout.events().subscribe(events::add);
        var policy = Policy.compose(circuitBreaker).and(timeout)
                .and(new SignalWhenDone(returned, PatternKind.CIRCUIT_BREAKER)).and(bulkheadLeavingLate());

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        assertThat(circuitBreaker.failureRate()).isZero();
        released.countDown();
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(runs).hasValue(0);
        assertThat(events).singleElement().isInstanceOfSatisfying(TimeoutEvent.Failed.class,
                failed -> assertThat(failed.failure()).isInstanceOf(BulkheadFullException.class));
    }

    @Test
    void should_keepCircuitClosed_when_aTimeoutOutsideItExpiresRightAfterTheWaitForAPermit() throws Exception {
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var inner = Timeout.of("inner", TimeoutConfig.of(LONG));
        inner.events().subscribe(events::add);
        var returned = new CountDownLatch(1);
        var policy = Policy.compose(timeout(true)).and(new SignalWhenDone(returned, PatternKind.CIRCUIT_BREAKER))
                .and(circuitBreaker).and(inner).and(bulkheadLeavingLate());

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, BulkheadFullException.class);
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(events).singleElement().isInstanceOf(TimeoutEvent.Failed.class);
        assertThat(circuitBreaker.failureRate()).isZero();
        assertThat(runs).hasValue(0);
    }

    @Test
    void should_reportTheTimeout_when_itExpiresDuringTheBackoffAfterARejection() throws Exception {
        var retry = Retry.of("retry", RetryConfig.defaults().withInitialDelay(LONG).withShouldRetry(e -> true));
        var policy = Policy.compose(timeout(true)).and(retry).and(fullBulkhead(Duration.ofMillis(1)));

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(runs).hasValue(0);
    }

    @Test
    void should_reportTheTimeout_when_aCustomPatternHandlesTheRejection() throws Exception {
        var policy = Policy.compose(timeout(true)).and(new SlowFallback(released))
                .and(fullBulkhead(Duration.ofMillis(1)));

        var outcome = policy.outcome(runs::incrementAndGet);

        assertFailedWith(outcome, ResilientTimeoutException.class);
        assertThat(runs).hasValue(0);
    }

    private static final class SlowFallback extends Resilient {

        private final CountDownLatch released;

        private SlowFallback(CountDownLatch released) {
            this.released = released;
        }

        @Override
        public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
            try {
                return operation.execute();
            } catch (BulkheadFullException e) {
                try {
                    released.await();
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                }
                throw e;
            }
        }
    }

    private static final class SignalWhenDone extends Resilient {

        private final CountDownLatch done;
        private final PatternKind patternKind;

        private SignalWhenDone(CountDownLatch done) {
            this(done, PatternKind.CUSTOM);
        }

        private SignalWhenDone(CountDownLatch done, PatternKind patternKind) {
            this.done = done;
            this.patternKind = patternKind;
        }

        @Override
        public PatternKind patternKind() {
            return patternKind;
        }

        @Override
        public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
            try {
                return operation.execute();
            } finally {
                done.countDown();
            }
        }
    }

    private static Timeout timeout(boolean cancelOnTimeout) {
        return Timeout.of("timeout", TimeoutConfig.of(SHORT).withCancelOnTimeout(cancelOnTimeout));
    }

    private static Retry retryOnAnything() {
        return Retry.of("retry", RetryConfig.defaults().withInitialDelay(Duration.ZERO).withShouldRetry(e -> true));
    }

    private static RateLimiter spentRateLimiter(Duration period) {
        var rateLimiter = RateLimiter.of("limiter", RateLimiterConfig.of(1, period).withMaxWait(LONG));
        rateLimiter.call(() -> "uses the only permit");
        return rateLimiter;
    }

    private static void assertFailedWith(Outcome<?> outcome, Class<? extends Exception> type) {
        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class,
                failure -> assertThat(failure.cause()).isInstanceOf(type));
    }

    private Bulkhead fullBulkhead(Duration maxWait) throws InterruptedException {
        var full = Bulkhead.of("full", BulkheadConfig.of(1).withMaxWait(maxWait));
        var occupied = new CountDownLatch(1);
        full.callAsync(() -> {
            occupied.countDown();
            released.await();
            return "holder";
        });
        occupied.await();
        return full;
    }

    private Bulkhead bulkheadLeavingLate() throws InterruptedException {
        var full = fullBulkhead(Duration.ofMillis(1));
        full.events().subscribe(event -> {
            if (event instanceof BulkheadEvent.Rejected) {
                try {
                    released.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        return full;
    }

    private void fillBulkhead() {
        var occupied = new CountDownLatch(1);
        holder = bulkhead.callAsync(() -> {
            occupied.countDown();
            released.await();
            return "holder";
        });
        try {
            occupied.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void releaseBulkhead() throws Exception {
        released.countDown();
        holder.get(5, TimeUnit.SECONDS);
    }

    private void awaitBulkheadRejection() throws InterruptedException {
        assertThat(bulkheadRejected.await(5, TimeUnit.SECONDS)).isTrue();
    }
}

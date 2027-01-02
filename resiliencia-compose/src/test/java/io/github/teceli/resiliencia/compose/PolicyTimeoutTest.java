package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Integration tests for the real Timeout pattern composed in a Policy,
 * including the optimum per-attempt ordering: Retry outside, Timeout inside.
 */
class PolicyTimeoutTest {

    @Test
    void should_throwResilienciaTimeoutException_when_composedOperationExceedsTimeout() {
        var policy = Policy.compose(Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(50))));

        assertThrows(ResilientTimeoutException.class, () ->
            policy.call(PolicyTimeoutTest::blockUntilInterrupted));
    }

    @Test
    void should_returnFailureWithTheTimeout_when_composedOperationExceedsTimeout() {
        var policy = Policy.compose(Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(50))));

        var outcome = policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isInstanceOf(ResilientTimeoutException.class));
    }

    @Test
    void should_retryAfterPerAttemptTimeout_when_retryWrapsTimeout() {
        var attempts = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(100)));
        var policy = Policy.compose(retry).and(timeout);

        var result = policy.call(() -> {
            if (attempts.incrementAndGet() == 1) {
                return blockUntilInterrupted();
            }
            return "recovered";
        });

        assertThat(result).isEqualTo("recovered");
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    void should_exhaustRetries_when_everyAttemptTimesOut() {
        var attempts = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(50)));
        var policy = Policy.compose(retry).and(timeout);

        assertThrows(ResilientTimeoutException.class, () -> policy.call(() -> {
            attempts.incrementAndGet();
            return blockUntilInterrupted();
        }));

        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    void should_returnTheTimeout_when_retryRejectsTheTimeout() {
        var policy = Policy.compose(Retry.of("retry-under-test")).and(shortTimeout());

        var outcome = policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertTimedOut(outcome);
    }

    @Test
    void should_returnTheTimeout_when_everyAttemptTimesOut() {
        var policy = Policy.compose(retryOnAnything()).and(shortTimeout());

        var outcome = policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertTimedOut(outcome);
    }

    @Test
    void should_returnTheTimeout_when_retryAndTimeoutAreInNestedPolicy() {
        var nested = Policy.compose(Retry.of("retry-under-test")).and(shortTimeout());
        var policy = Policy.compose(CircuitBreaker.of("breaker-under-test")).and(nested);

        var outcome = policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertTimedOut(outcome);
    }

    @Test
    void should_returnFailure_when_lastAttemptFailsAfterAnEarlierTimeout() {
        var attempts = new AtomicInteger(0);
        var policy = Policy.compose(retryOnAnything()).and(shortTimeout());

        var outcome = policy.outcome(() -> {
            if (attempts.incrementAndGet() == 1) {
                return blockUntilInterrupted();
            }
            throw new UncheckedIOException(new IOException("down"));
        });

        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, f ->
                assertThat(f.cause()).isInstanceOf(UncheckedIOException.class));
    }

    @ParameterizedTest
    @CsvSource({"20, 30000, total", "30000, 20, attempt"})
    void should_nameTheTimeoutThatExpired_when_thereAreTwo(long totalMillis, long attemptMillis, String expired) {
        var policy = Policy.compose(Timeout.of("total", TimeoutConfig.of(Duration.ofMillis(totalMillis))))
                .and(Retry.of("orders"))
                .and(Timeout.of("attempt", TimeoutConfig.of(Duration.ofMillis(attemptMillis))));

        var outcome = policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(failure.cause()).isInstanceOfSatisfying(ResilientTimeoutException.class,
                        timeout -> assertThat(timeout.name()).isEqualTo(expired)));
    }

    @Test
    void should_returnFailure_when_operationWrapsATimeoutInItsOwnException() {
        var wrapper = new IllegalStateException("order failed",
                new ResilientTimeoutException("orders", Duration.ofSeconds(1)));
        var policy = Policy.compose(shortTimeout());

        var outcome = policy.outcome(() -> {
            throw wrapper;
        });

        assertThat(outcome).isEqualTo(new Outcome.Failure<>(wrapper));
    }

    @Test
    void should_throwTimeout_when_callTimesOutInsideRetry() {
        var policy = Policy.compose(Retry.of("retry-under-test")).and(shortTimeout());

        var exception = assertThrows(ResilientTimeoutException.class, () ->
                policy.call(PolicyTimeoutTest::blockUntilInterrupted));

        assertThat(exception.timeout()).isEqualTo(Duration.ofMillis(50));
    }

    @Test
    void should_interruptOperationThroughChain_when_asyncCallCancelled() throws Exception {
        var operationStarted = new CountDownLatch(1);
        var operationInterrupted = new CountDownLatch(1);
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofSeconds(30)));
        var policy = Policy.compose(retry).and(timeout);

        var future = policy.callAsync(() -> {
            operationStarted.countDown();
            try {
                Thread.sleep(Duration.ofSeconds(30));
                return "never";
            } catch (InterruptedException e) {
                operationInterrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        });
        assertThat(operationStarted.await(5, TimeUnit.SECONDS)).isTrue();

        future.cancel(true);

        assertThat(operationInterrupted.await(5, TimeUnit.SECONDS))
                .as("cancellation should interrupt the operation through Retry and Timeout")
                .isTrue();
        assertThat(future.isCancelled()).isTrue();
    }

    private static void assertTimedOut(Outcome<String> outcome) {
        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(failure.cause()).isInstanceOfSatisfying(ResilientTimeoutException.class,
                        expired -> assertThat(expired.timeout()).isEqualTo(Duration.ofMillis(50))));
    }

    @Test
    void should_openCircuit_when_innerTimeoutExpiresAndRecordOnDoesNotListIt() {
        var circuitBreaker = CircuitBreaker.of("breaker-under-test", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(2)
                .withRecordOn(List.of(IOException.class)));
        var policy = Policy.useOptimumOrder(circuitBreaker, shortTimeout());

        policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);
        policy.outcome(PolicyTimeoutTest::blockUntilInterrupted);

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Open.class);
    }

    private static Timeout shortTimeout() {
        return Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(50)));
    }

    private static Retry retryOnAnything() {
        return Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ZERO)
                .withShouldRetry(e -> true));
    }

    /**
     * Blocks until interrupted by the timeout; converts the interrupt into an unchecked
     * exception as any interruption-aware operation would.
     */
    private static String blockUntilInterrupted() {
        try {
            Thread.sleep(Duration.ofSeconds(30));
            return "never";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}

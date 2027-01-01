package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerEvent;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyCancellationTest {

    private static final Duration LONG = Duration.ofSeconds(30);
    private static final Duration SHORT = Duration.ofMillis(50);

    @Test
    void should_keepCircuitClosed_when_callersCancelThroughRetryAndTimeout() throws InterruptedException {
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(5));
        var policy = Policy.compose(circuitBreaker)
                .and(Retry.of("retry", RetryConfig.defaults().withShouldRetry(e -> true)))
                .and(Timeout.of("timeout", TimeoutConfig.of(LONG)));

        for (int i = 0; i < 5; i++) {
            cancelWhileRunning(policy);
        }

        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }

    @Test
    void should_openCircuit_when_outerTimeoutInterruptsAHungCall() throws InterruptedException {
        var opened = new CountDownLatch(1);
        var policy = Policy.compose(Timeout.of("timeout", TimeoutConfig.of(SHORT))).and(breakerSignalling(opened));

        policy.outcome(() -> blockUntilInterrupted(new CountDownLatch(1)));

        assertThat(opened.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void should_openCircuit_when_outerTimeoutExpiresThroughAnInnerTimeout() throws InterruptedException {
        var opened = new CountDownLatch(1);
        var policy = Policy.compose(Timeout.of("outer", TimeoutConfig.of(SHORT)))
                .and(Timeout.of("inner", TimeoutConfig.of(LONG)))
                .and(breakerSignalling(opened));

        policy.outcome(() -> blockUntilInterrupted(new CountDownLatch(1)));

        assertThat(opened.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void should_reopenCircuit_when_outerTimeoutInterruptsATestCallThatRecordOnDoesNotCover()
            throws InterruptedException {
        var reasons = new LinkedBlockingQueue<CircuitBreakerEvent.Reason>();
        var circuitBreaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults()
                .withSlidingWindowSize(1)
                .withPermittedCallsInHalfOpenState(1)
                .withWaitDurationInOpenState(Duration.ZERO)
                .withRecordOn(List.of(IOException.class)));
        circuitBreaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Opened opened) {
                reasons.add(opened.reason());
            }
        });
        circuitBreaker.outcome(() -> {
            throw new IOException("down");
        });
        assertThat(reasons.poll(5, TimeUnit.SECONDS)).isEqualTo(CircuitBreakerEvent.Reason.FAILURE_RATE_EXCEEDED);
        var policy = Policy.compose(Timeout.of("timeout", TimeoutConfig.of(SHORT))).and(circuitBreaker);

        policy.outcome(() -> blockUntilInterrupted(new CountDownLatch(1)));

        assertThat(reasons.poll(5, TimeUnit.SECONDS)).isEqualTo(CircuitBreakerEvent.Reason.TEST_CALL_FAILED);
    }

    private static CircuitBreaker breakerSignalling(CountDownLatch opened) {
        var breaker = CircuitBreaker.of("breaker", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        breaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Opened) {
                opened.countDown();
            }
        });
        return breaker;
    }

    private static void cancelWhileRunning(Policy policy) throws InterruptedException {
        var started = new CountDownLatch(1);
        var caller = Thread.ofVirtual().start(() -> policy.outcome(() -> blockUntilInterrupted(started)));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        caller.interrupt();

        assertThat(caller.join(Duration.ofSeconds(5))).isTrue();
    }

    private static String blockUntilInterrupted(CountDownLatch started) {
        started.countDown();
        try {
            Thread.sleep(LONG);
            return "never";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}

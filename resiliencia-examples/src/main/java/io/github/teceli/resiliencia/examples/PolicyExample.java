package io.github.teceli.resiliencia.examples;

import io.github.teceli.resiliencia.compose.InvalidPolicyException;
import io.github.teceli.resiliencia.compose.Policy;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Example: composing several patterns with Policy.
 *
 * <ol>
 *   <li>Retry around a per-attempt Timeout</li>
 *   <li>{@code useOptimumOrder} sorts patterns into the recommended order</li>
 *   <li>An invalid order (Bulkhead wrapping Timeout) is rejected at construction</li>
 * </ol>
 */
public final class PolicyExample {
    private static final Logger log = LoggerFactory.getLogger(PolicyExample.class);

    private static final int MAX_ATTEMPTS = 3;
    private static final Duration INITIAL_DELAY = Duration.ofMillis(20);

    private PolicyExample() {
    }

    public static void main(String[] args) {
        log.info("=== Policy ===");
        exampleRetryWithTimeout();
        exampleOptimumOrder();
        exampleInvalidOrder();
    }

    static void exampleRetryWithTimeout() {
        log.info("Example 1: Retry around a per-attempt Timeout");

        var attempts = new AtomicInteger();

        var retry = Retry.of("outer-retry", RetryConfig.defaults()
                .withMaxAttempts(MAX_ATTEMPTS)
                .withInitialDelay(INITIAL_DELAY)
                .withShouldRetry(error -> true));
        var timeout = Timeout.of("per-attempt", TimeoutConfig.of(Duration.ofMillis(100)));

        // First attempt is too slow and times out; the second one succeeds
        var policy = Policy.compose(retry).and(timeout);

        var result = policy.call(() -> {
            var attempt = attempts.incrementAndGet();
            pause(attempt == 1 ? Duration.ofSeconds(1) : Duration.ofMillis(10));
            return "succeeded on attempt " + attempt;
        });

        log.info("Result: {}", result);
    }

    static void exampleOptimumOrder() {
        log.info("Example 2: useOptimumOrder");

        var retry = Retry.of("retry", RetryConfig.defaults()
                .withMaxAttempts(MAX_ATTEMPTS)
                .withInitialDelay(INITIAL_DELAY));
        var timeout = Timeout.of("timeout", TimeoutConfig.of(Duration.ofSeconds(1)));
        var breaker = CircuitBreaker.of("breaker");

        // Passed in arbitrary order; the policy runs them as Retry -> CircuitBreaker -> Timeout
        var policy = Policy.useOptimumOrder(timeout, retry, breaker);

        log.info("Result: {}", policy.call(() -> "composed in optimum order"));
    }

    static void exampleInvalidOrder() {
        log.info("Example 3: Invalid order is rejected");

        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(10));
        var timeout = Timeout.of("timeout", TimeoutConfig.of(Duration.ofSeconds(1)));

        try {
            Policy.compose(bulkhead).and(timeout);
        } catch (InvalidPolicyException e) {
            log.warn("Rejected at construction: {}", e.getMessage());
            log.warn("Suggested fix: {}", e.suggestedFix());
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }
}

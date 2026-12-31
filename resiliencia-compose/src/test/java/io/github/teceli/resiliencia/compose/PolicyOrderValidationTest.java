package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for Policy pattern order validation and Policy.useOptimumOrder order resolution.
 * Uses fake patterns per kind — the real Timeout/CircuitBreaker/Bulkhead/RateLimiter
 * patterns don't exist yet; the guardrail only depends on {@link Resilient#patternKind()}.
 */
class PolicyOrderValidationTest {

    @Test
    void should_throwInvalidPolicyException_when_retryWrapsCircuitBreaker() {
        var retry = fakePattern(PatternKind.RETRY);
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);

        var composedPolicy = Policy.compose(retry);

        var exception = assertThrows(InvalidPolicyException.class,
            () -> composedPolicy.and(circuitBreaker));

        assertThat(exception.getMessage())
            .contains("Retry")
            .contains("CircuitBreaker");
        assertThat(exception.suggestedFix())
            .contains("CircuitBreaker before Retry");
    }

    @Test
    void should_throwInvalidPolicyException_when_retryWrapsCircuitBreakerTransitively() {
        // Retry -> Bulkhead -> CircuitBreaker: the conflicting pair is not adjacent,
        // but the Retry sitting further out must still reject the CircuitBreaker added last.
        var retry = fakePattern(PatternKind.RETRY);
        var bulkhead = fakePattern(PatternKind.BULKHEAD);
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);

        var retryThenBulkhead = Policy.compose(retry).and(bulkhead);

        assertThrows(InvalidPolicyException.class, () ->
            retryThenBulkhead.and(circuitBreaker));
    }

    @Test
    void should_throwInvalidPolicyException_when_realRetryWrapsCircuitBreaker() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10)));
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);


        var exception = assertThrows(InvalidPolicyException.class,
            () -> Policy.compose(retry).and(circuitBreaker));

        assertThat(exception.getMessage())
            .contains("Retry")
            .contains("CircuitBreaker");
        assertThat(exception.suggestedFix())
            .contains("CircuitBreaker before Retry");
    }

    @Test
    void should_logWarnAndSucceed_when_timeoutWrapsRetry() {
        var timeout = fakePattern(PatternKind.TIMEOUT);
        var retry = fakePattern(PatternKind.RETRY);

        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(timeout).and(retry)));

        assertThat(stderr)
                .contains("WARN")
                .contains("Timeout wraps Retry");
    }

    @Test
    void should_suppressTimeoutWrapsRetryWarn_when_retryHasOverallDeadline() {
        var timeout = fakePattern(PatternKind.TIMEOUT);
        var retryWithDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withOverallDeadline(Duration.ofMillis(5_000)));

        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(timeout).and(retryWithDeadline)));

        assertThat(stderr).doesNotContain("WARN");
    }

    @Test
    void should_throwInvalidPolicyException_when_bulkheadWrapsCircuitBreaker() {
        var bulkhead = fakePattern(PatternKind.BULKHEAD);
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);

        var composedPolicy = Policy.compose(bulkhead);

        var exception = assertThrows(InvalidPolicyException.class,
            () -> composedPolicy.and(circuitBreaker));

        assertThat(exception.getMessage())
            .contains("Bulkhead")
            .contains("CircuitBreaker");
        assertThat(exception.suggestedFix())
            .contains("CircuitBreaker before Bulkhead");
    }

    @Test
    void should_throwInvalidPolicyException_when_bulkheadWrapsRateLimiter() {
        var bulkhead = fakePattern(PatternKind.BULKHEAD);
        var rateLimiter = fakePattern(PatternKind.RATE_LIMITER);

        var composedPolicy = Policy.compose(bulkhead);

        var exception = assertThrows(InvalidPolicyException.class,
            () -> composedPolicy.and(rateLimiter));

        assertThat(exception.getMessage())
            .contains("Bulkhead")
            .contains("RateLimiter");
        assertThat(exception.suggestedFix())
            .contains("RateLimiter before Bulkhead");
    }

    @Test
    void should_logWarnAndSucceed_when_retryWrapsRateLimiter() {
        var retry = fakePattern(PatternKind.RETRY);
        var rateLimiter = fakePattern(PatternKind.RATE_LIMITER);

        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(retry).and(rateLimiter)));

        assertThat(stderr)
                .contains("WARN")
                .contains("Retry wraps RateLimiter");
    }

    @Test
    void should_logWarnAndSucceed_when_retryWrapsBulkhead() {
        var retry = fakePattern(PatternKind.RETRY);
        var bulkhead = fakePattern(PatternKind.BULKHEAD);

        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(retry).and(bulkhead)));

        assertThat(stderr)
                .contains("WARN")
                .contains("Retry wraps Bulkhead");
    }

    @Test
    void should_executeConstructedPolicy_when_timeoutWrapsRetry() {
        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT))
                .and(fakePattern(PatternKind.RETRY));

        assertThat(policy.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_resolveOptimumOrder_when_useOptimumOrderReceivesShuffledPatterns() {
        var callOrder = new ArrayList<String>();

        var policy = Policy.useOptimumOrder(
                recordingPattern(PatternKind.TIMEOUT, callOrder),
                recordingPattern(PatternKind.BULKHEAD, callOrder),
                recordingPattern(PatternKind.RETRY, callOrder),
                recordingPattern(PatternKind.RATE_LIMITER, callOrder),
                recordingPattern(PatternKind.CIRCUIT_BREAKER, callOrder));

        var result = policy.call(() -> {
            callOrder.add("operation");
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(callOrder).containsExactly(
                "RATE_LIMITER", "CIRCUIT_BREAKER", "BULKHEAD", "RETRY", "TIMEOUT", "operation");
    }

    @Test
    void should_placeCustomPatternInnermost_when_useOptimumOrderReceivesUnknownKind() {
        var callOrder = new ArrayList<String>();

        var policy = Policy.useOptimumOrder(
                recordingPattern(PatternKind.CUSTOM, callOrder),
                recordingPattern(PatternKind.RETRY, callOrder),
                recordingPattern(PatternKind.RATE_LIMITER, callOrder));

        policy.call(() -> {
            callOrder.add("operation");
            return "done";
        });

        assertThat(callOrder).containsExactly("RATE_LIMITER", "RETRY", "CUSTOM", "operation");
    }

    @Test
    void should_constructWithoutWarnOrException_when_fullOptimumOrderComposedExplicitly() {
        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(fakePattern(PatternKind.RATE_LIMITER))
                        .and(fakePattern(PatternKind.CIRCUIT_BREAKER))
                        .and(fakePattern(PatternKind.BULKHEAD))
                        .and(fakePattern(PatternKind.RETRY))
                        .and(fakePattern(PatternKind.TIMEOUT))));

        assertThat(stderr).doesNotContain("WARN");
    }

    @Test
    void should_constructWithoutWarnOrException_when_useOptimumOrderResolvesShuffledInput() {
        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.useOptimumOrder(
                        fakePattern(PatternKind.TIMEOUT),
                        fakePattern(PatternKind.RETRY),
                        fakePattern(PatternKind.CIRCUIT_BREAKER))));

        assertThat(stderr).doesNotContain("WARN");
    }

    @Test
    void should_constructWithoutWarnOrException_when_circuitBreakerWrapsRetry() {
        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(fakePattern(PatternKind.CIRCUIT_BREAKER))
                        .and(fakePattern(PatternKind.RETRY))));

        assertThat(stderr).doesNotContain("WARN");
    }

    @Test
    void should_throwInvalidPolicyException_when_retryWrapsPolicyContainingCircuitBreaker() {
        // Nesting a Policy must not bypass the guardrail a flat chain would have hit:
        // Retry -> (CircuitBreaker) is still Retry wrapping CircuitBreaker at runtime.
        var retry = fakePattern(PatternKind.RETRY);
        var nestedCircuitBreakerPolicy = Policy.compose(fakePattern(PatternKind.CIRCUIT_BREAKER));

        var composedPolicy = Policy.compose(retry);

        var exception = assertThrows(InvalidPolicyException.class,
            () -> composedPolicy.and(nestedCircuitBreakerPolicy));

        assertThat(exception.getMessage())
            .contains("Retry")
            .contains("CircuitBreaker");
    }

    @Test
    void should_throwInvalidPolicyException_when_policyContainingRetryWrapsCircuitBreaker() {
        // Same guardrail, but the offending pattern (Retry) sits inside the outer nested Policy
        // instead of the new pattern being added.
        var nestedRetryPolicy = Policy.compose(fakePattern(PatternKind.RETRY));
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);

        var composedPolicy = Policy.compose(nestedRetryPolicy);

        assertThrows(InvalidPolicyException.class, () -> composedPolicy.and(circuitBreaker));
    }

    @Test
    void should_logWarnAndSucceed_when_policyContainingTimeoutWrapsPolicyContainingRetry() {
        var nestedTimeoutPolicy = Policy.compose(fakePattern(PatternKind.TIMEOUT));
        var nestedRetryPolicy = Policy.compose(fakePattern(PatternKind.RETRY));

        var stderr = captureStdErr(() -> assertThatNoException()
                .isThrownBy(() -> Policy.compose(nestedTimeoutPolicy).and(nestedRetryPolicy)));

        assertThat(stderr)
                .contains("WARN")
                .contains("Timeout wraps Retry");
    }

    @Test
    void should_suppressTimeoutWrapsRetryWarn_when_nestedPolicyRetryHasOverallDeadline() {
        // The Retry with its own deadline sits inside a nested Policy rather than being added
        // directly — hasOwnDeadline() must flatten through the nesting for suppression to still work.
        var timeout = fakePattern(PatternKind.TIMEOUT);
        var retryWithDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withOverallDeadline(Duration.ofMillis(5_000)));
        var nestedRetryPolicy = Policy.compose(retryWithDeadline);

        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(timeout).and(nestedRetryPolicy)));

        assertThat(stderr).doesNotContain("WARN");
    }

    @Test
    void should_throwInvalidPolicyException_when_useOptimumOrderReceivesNoPatterns() {
        var exception = assertThrows(InvalidPolicyException.class, Policy::<String>useOptimumOrder);
        assertThat(exception).hasMessageContaining("at least one pattern");
    }

    @Test
    void should_throwNullPointerException_when_useOptimumOrderReceivesNullPattern() {
        assertThatNullPointerException()
            .isThrownBy(() -> Policy.useOptimumOrder(fakePattern(PatternKind.RETRY), null));
    }

    /**
     * A pass-through pattern that only reports the given kind — enough for order validation,
     * which never looks at behavior.
     */
    private static Resilient fakePattern(PatternKind kind) {
        return recordingPattern(kind, new ArrayList<>());
    }

    /**
     * A pass-through pattern reporting the given kind that records its kind name into
     * {@code callOrder} when invoked, so tests can assert the resolved execution order.
     */
    private static Resilient recordingPattern(PatternKind kind, List<String> callOrder) {
        return new Resilient() {
            @Override
            public <T> T call(Operation<T> operation) throws ResilientException {
                callOrder.add(kind.name());
                return operation.execute();
            }

            @Override
            public <T> Outcome<T> outcome(Operation<T> operation) {
                throw new UnsupportedOperationException();
            }

            @Override
            public PatternKind patternKind() {
                return kind;
            }
        };
    }

    /**
     * Runs the action while System.Err is redirected to a buffer and returns what was written.
     * slf4j-simple (the test-scoped SLF4J provider) writes to System.Err, resolved at write
     * time, so WARN output from Policy lands in the buffer.
     */
    private static String captureStdErr(Runnable action) {
        var original = System.err;
        var buffer = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}

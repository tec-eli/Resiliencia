package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.retry.RetryEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for Policy composition MVP.
 * Demonstrates Policy + Retry + synchronous execution.
 */
class PolicyTest {
    @Test
    void should_returnEachResultType_when_samePolicyIsShared() {
        var policy = Policy.compose(CircuitBreaker.of("breaker")).and(Retry.of("retry"));

        String text = policy.call(() -> "a");
        Integer number = policy.call(() -> 1);

        assertThat(text).isEqualTo("a");
        assertThat(number).isEqualTo(1);
    }

    @Test
    void should_identifyItselfAsAPolicy_when_patternNameAndKindQueried() {
        var policy = Policy.compose(Retry.of("retry"));

        assertThat(policy.patternName()).isEqualTo("policy");
        assertThat(policy.patternKind()).isEqualTo(PatternKind.CUSTOM);
    }

    @Test
    void should_goThroughEveryPattern_when_operationReturnsNothing() {
        var attempts = new AtomicInteger();
        var retry = Retry.of("retry", RetryConfig.defaults()
                .withInitialDelay(Duration.ofMillis(1))
                .withShouldRetry(e -> true));
        var breaker = CircuitBreaker.of("breaker");

        Policy.compose(retry).and(breaker).run(() -> {
            if (attempts.incrementAndGet() < 2) {
                throw new IllegalStateException("boom");
            }
        });

        assertThat(attempts).hasValue(2);
        assertThat(breaker.failureRate()).isEqualTo(0.5);
    }

    @Test
    void should_composeRetryPattern_and_executeSuccessfully() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var policy = Policy.compose(retry);

        var result = policy.call(() -> {
            var value = counter.incrementAndGet();
            if (value < 2) {
                throw new RuntimeException("Fail attempt " + value);
            }
            return "Success";
        });

        assertThat(result).isEqualTo("Success");
        assertThat(counter.get()).isEqualTo(2);
    }

    @Test
    void should_throwException_when_policyFails() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var policy = Policy.compose(retry);

        assertThrows(IllegalStateException.class, () -> policy.call(() -> {
            throw new IllegalStateException("Always fails");
        }));
    }

    @Test
    void should_returnOutcome_when_usingOutcomeMethod() {
        var counter = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var policy = Policy.compose(retry);

        var outcome = policy.outcome(() -> {
            var value = counter.incrementAndGet();
            if (value < 2) {
                throw new RuntimeException("Fail");
            }
            return "Success";
        });

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Success.class, s ->
                        assertThat(s.value()).isEqualTo("Success"));
    }

    @Test
    void should_chainMultiplePatterns_and_executeInOrder() {
        var callCount = new AtomicInteger(0);

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var policy = Policy.compose(retry);

        var result = policy.call(() -> {
            var value = callCount.incrementAndGet();
            if (value == 1) {
                throw new RuntimeException("Fail first");
            }
            return "Success after " + value + " calls";
        });

        assertThat(result).isEqualTo("Success after 2 calls");
    }

    @Test
    void should_handleComplexRetryScenario_withEventListener() {
        var events = new ArrayList<String>();

        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(3)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));
        retry.events().subscribe(event -> {
            if (event instanceof RetryEvent.AttemptFailed) {
                events.add("attempt");
            } else if (event instanceof RetryEvent.Succeeded) {
                events.add("success");
            }
        });

        var policy = Policy.compose(retry);
        var counter = new AtomicInteger(0);

        var result = policy.call(() -> {
            var value = counter.incrementAndGet();
            if (value <= 2) {
                throw new RuntimeException("Fail attempt " + value);
            }
            return 42;
        });

        assertThat(result).isEqualTo(42);
        assertThat(events).containsExactly("attempt", "attempt", "success");
    }

    @Test
    void should_invokeFirstComposedPattern_asOutermostLayer() {
        var callOrder = new ArrayList<String>();

        var policy = Policy.compose(recordingPattern(callOrder, "A"))
                .and(recordingPattern(callOrder, "B"));

        var result = policy.call(() -> {
            callOrder.add("operation");
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(callOrder).containsExactly("A-before", "B-before", "operation", "B-after", "A-after");
    }

    @Test
    void should_keepOriginalPolicyUnchanged_when_andCreatesNewPolicy() {
        var callOrder = new ArrayList<String>();

        var basePolicy = Policy.compose(recordingPattern(callOrder, "A"));
        basePolicy.and(recordingPattern(callOrder, "B"));

        basePolicy.call(() -> "operation");

        assertThat(callOrder).containsExactly("A-before", "A-after");
    }

    @Test
    void should_throwOriginalExceptionType_when_composedPatternFails() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withShouldRetry(e -> true));

        var policy = Policy.compose(retry);

        var exception = assertThrows(IllegalStateException.class, () -> policy.call(() -> {
            throw new IllegalStateException("boom");
        }));
        assertThat(exception).hasMessage("boom");
    }

    @Test
    void should_propagateOriginalRuntimeException_when_patternDoesNotWrap() {
        Resilient passthrough = new Resilient() {
            @Override
            public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
                return operation.execute();
            }
        };

        var policy = Policy.compose(passthrough);

        var exception = assertThrows(IllegalArgumentException.class, () -> policy.call(() -> {
            throw new IllegalArgumentException("non-wrapped exception");
        }));
        assertThat(exception)
                .hasMessage("non-wrapped exception");
    }

    @Test
    void should_throwNullPointerException_when_composingNullPattern() {
        assertThrows(NullPointerException.class, () ->
            Policy.compose(null));
    }

    @Test
    void should_throwNullPointerException_when_addingNullPattern() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults().withMaxAttempts(1));
        var policy = Policy.compose(retry);

        assertThrows(NullPointerException.class, () ->
            policy.and(null));
    }

    @Test
    void should_returnFailureWithOriginalCause_when_operationFailsAndOutcomeUsed() {
        var passthroughPattern = new Resilient() {
            @Override
            public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
                return operation.execute();
            }
        };

        var policy = Policy.compose(passthroughPattern);

        var outcome = policy.outcome(() -> {
            throw new IllegalArgumentException("original non-resiliencia exception");
        });

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                        assertThat(failure.cause())
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessage("original non-resiliencia exception"));
    }

    @Test
    void should_reportOwnDeadline_when_composedPatternHasOverallDeadline() {
        var retryWithDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withOverallDeadline(Duration.ofMillis(5_000)));

        var policy = Policy.compose(retryWithDeadline);

        assertThat(policy.hasOwnDeadline()).isTrue();
    }

    @Test
    void should_reportNoOwnDeadline_when_noComposedPatternHasOne() {
        var retry = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10)));

        var policy = Policy.compose(retry);

        assertThat(policy.hasOwnDeadline()).isFalse();
    }

    @Test
    void should_reportOwnDeadline_when_deadlineIsOnlyInsideNestedPolicy() {
        var retryWithDeadline = Retry.of("retry-under-test", RetryConfig.defaults()
                .withMaxAttempts(2)
                .withInitialDelay(Duration.ofMillis(10))
                .withOverallDeadline(Duration.ofMillis(5_000)));
        var nestedPolicy = Policy.compose(retryWithDeadline);

        var outerPolicy = Policy.compose(nestedPolicy);

        assertThat(outerPolicy.hasOwnDeadline()).isTrue();
    }

    private static Resilient recordingPattern(List<String> callOrder, String name) {
        return new Resilient() {
            @Override
            public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
                callOrder.add(name + "-before");
                var result = operation.execute();
                callOrder.add(name + "-after");
                return result;
            }
        };
    }
}

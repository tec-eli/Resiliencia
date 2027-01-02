package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PolicyOrderValidationTest {

    @ParameterizedTest
    @EnumSource(value = PatternKind.class, names = {"CIRCUIT_BREAKER", "RATE_LIMITER", "BULKHEAD", "TIMEOUT", "CUSTOM"})
    void should_constructWithoutWarning_when_retryIsOutside(PatternKind inner) {
        var policy = Policy.compose(fakePattern(PatternKind.RETRY)).and(fakePattern(inner));

        assertThat(policy.warnings()).isEmpty();
    }

    @Test
    void should_throwInvalidPolicyException_when_bulkheadWrapsTimeout() {
        var bulkhead = Policy.compose(fakePattern(PatternKind.BULKHEAD));
        var timeout = fakePattern(PatternKind.TIMEOUT);

        var exception = assertThrows(InvalidPolicyException.class, () -> bulkhead.and(timeout));

        assertThat(exception)
                .hasMessageStartingWith("Bulkhead wraps Timeout")
                .hasMessageEndingWith(". " + exception.suggestedFix() + ".");
        assertThat(exception.suggestedFix()).contains("Timeout before Bulkhead");
    }

    @Test
    void should_throwInvalidPolicyException_when_bulkheadWrapsTimeoutTransitively() {
        var policy = Policy.compose(fakePattern(PatternKind.BULKHEAD)).and(fakePattern(PatternKind.RETRY));
        var timeout = fakePattern(PatternKind.TIMEOUT);

        assertThrows(InvalidPolicyException.class, () -> policy.and(timeout));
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

    @ParameterizedTest
    @EnumSource(value = PatternKind.class, names = {"CIRCUIT_BREAKER", "RATE_LIMITER"})
    void should_warn_when_bulkheadWrapsAPatternThatRejects(PatternKind inner) {
        var policy = Policy.compose(fakePattern(PatternKind.BULKHEAD)).and(fakePattern(inner));

        assertThat(policy.warnings()).singleElement().satisfies(warning -> {
            assertThat(warning.outer()).isEqualTo(PatternKind.BULKHEAD);
            assertThat(warning.inner()).isEqualTo(inner);
        });
    }

    @Test
    void should_warn_when_bulkheadWrapsRetry() {
        var policy = Policy.compose(fakePattern(PatternKind.BULKHEAD)).and(fakePattern(PatternKind.RETRY));

        assertThat(policy.warnings()).singleElement().satisfies(warning -> {
            assertThat(warning.problem()).startsWith("Bulkhead wraps Retry");
            assertThat(warning.suggestedFix()).contains("Policy.compose(retry).and(bulkhead)");
        });
    }

    @Test
    void should_warn_when_retryWrapsRetry() {
        var policy = Policy.compose(fakePattern(PatternKind.RETRY)).and(fakePattern(PatternKind.RETRY));

        assertThat(policy.warnings()).singleElement()
                .extracting(PolicyValidationWarning::problem).asString().contains("Retry wraps Retry");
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
                "RETRY", "CIRCUIT_BREAKER", "RATE_LIMITER", "TIMEOUT", "BULKHEAD", "operation");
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

        assertThat(callOrder).containsExactly("RETRY", "RATE_LIMITER", "CUSTOM", "operation");
    }

    @Test
    void should_constructWithoutWarnOrException_when_fullOptimumOrderComposedExplicitly() {
        var stderr = captureStdErr(() ->
                assertThatNoException().isThrownBy(() -> Policy.compose(fakePattern(PatternKind.RETRY))
                        .and(fakePattern(PatternKind.CIRCUIT_BREAKER))
                        .and(fakePattern(PatternKind.RATE_LIMITER))
                        .and(fakePattern(PatternKind.TIMEOUT))
                        .and(fakePattern(PatternKind.BULKHEAD))));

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
    void should_throwInvalidPolicyException_when_bulkheadWrapsPolicyContainingTimeout() {
        var nested = Policy.compose(fakePattern(PatternKind.RETRY)).and(fakePattern(PatternKind.TIMEOUT));
        var policy = Policy.compose(fakePattern(PatternKind.BULKHEAD));

        assertThrows(InvalidPolicyException.class, () -> policy.and(nested));
    }

    @Test
    void should_throwInvalidPolicyException_when_policyContainingBulkheadWrapsTimeout() {
        var nested = Policy.compose(fakePattern(PatternKind.RETRY)).and(fakePattern(PatternKind.BULKHEAD));
        var policy = Policy.compose(nested);
        var timeout = fakePattern(PatternKind.TIMEOUT);

        assertThrows(InvalidPolicyException.class, () -> policy.and(timeout));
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
    void should_throwInvalidPolicyException_when_useOptimumOrderReceivesAPolicy() {
        var nested = Policy.compose(fakePattern(PatternKind.TIMEOUT));
        var retry = fakePattern(PatternKind.RETRY);

        var exception = assertThrows(InvalidPolicyException.class, () -> Policy.useOptimumOrder(retry, nested));

        assertThat(exception).hasMessageContaining("cannot sort a Policy");
    }

    @Test
    void should_warnForTheRetryWithoutDeadline_when_anotherRetryHasOne() {
        var nested = Policy.compose(retryWithDeadline()).and(fakePattern(PatternKind.RETRY));

        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(nested);

        assertThat(policy.warnings()).filteredOn(warning -> warning.outer() == PatternKind.TIMEOUT).hasSize(1);
    }

    @Test
    void should_reportTheSameWarnings_when_chainIsNestedOrFlat() {
        var flat = Policy.compose(fakePattern(PatternKind.TIMEOUT))
                .and(fakePattern(PatternKind.RETRY))
                .and(fakePattern(PatternKind.RETRY));
        var nested = Policy.compose(fakePattern(PatternKind.TIMEOUT))
                .and(Policy.compose(fakePattern(PatternKind.RETRY)).and(fakePattern(PatternKind.RETRY)));

        assertThat(nested.warnings()).extracting(PolicyValidationWarning::toString)
                .containsExactlyInAnyOrderElementsOf(
                        flat.warnings().stream().map(PolicyValidationWarning::toString).toList());
        assertThat(flat.warnings()).hasSize(3);
    }

    @Test
    void should_describeTheProblemAndTheFix_when_warningIsRead() {
        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(fakePattern(PatternKind.RETRY));

        var warning = policy.warnings().getFirst();

        assertThat(warning.outer()).isEqualTo(PatternKind.TIMEOUT);
        assertThat(warning.inner()).isEqualTo(PatternKind.RETRY);
        assertThat(warning.suggestedFix()).contains("overall deadline");
        assertThat(warning).hasToString(warning.problem() + ". " + warning.suggestedFix() + ".");
    }

    @Test
    void should_notChangeTheOriginal_when_patternIsAdded() {
        var original = Policy.compose(fakePattern(PatternKind.TIMEOUT));

        original.and(fakePattern(PatternKind.RETRY));

        assertThat(original.warnings()).isEmpty();
    }

    @Test
    void should_returnImmutableWarnings_when_read() {
        var warnings = Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(fakePattern(PatternKind.RETRY)).warnings();

        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(warnings::clear);
    }

    @ParameterizedTest
    @EnumSource(value = PatternKind.class, names = "CUSTOM", mode = EnumSource.Mode.EXCLUDE)
    void should_throwInvalidPolicyException_when_sameInstanceIsAddedTwice(PatternKind kind) {
        var pattern = fakePattern(kind);
        var policy = Policy.compose(pattern).and(fakePattern(PatternKind.CUSTOM));

        var exception = assertThrows(InvalidPolicyException.class, () -> policy.and(pattern));

        assertThat(exception).hasMessageContaining("twice in the chain");
        assertThat(exception.suggestedFix()).contains("another instance");
    }

    @Test
    void should_throwInvalidPolicyException_when_nestedPolicyRepeatsAnInstance() {
        var bulkhead = fakePattern(PatternKind.BULKHEAD);
        var policy = Policy.compose(fakePattern(PatternKind.RETRY)).and(bulkhead);
        var nested = Policy.compose(fakePattern(PatternKind.CUSTOM)).and(bulkhead);

        assertThrows(InvalidPolicyException.class, () -> policy.and(nested));
    }

    @Test
    void should_throwInvalidPolicyException_when_useOptimumOrderReceivesTheSameInstanceTwice() {
        var circuitBreaker = fakePattern(PatternKind.CIRCUIT_BREAKER);
        var retry = fakePattern(PatternKind.RETRY);

        var exception = assertThrows(InvalidPolicyException.class,
                () -> Policy.useOptimumOrder(circuitBreaker, retry, circuitBreaker));

        assertThat(exception).hasMessageContaining("twice in the chain");
    }

    @Test
    void should_nameThePattern_when_sameInstanceIsAddedTwice() {
        var circuitBreaker = CircuitBreaker.of("orders");
        var policy = Policy.compose(circuitBreaker);

        var exception = assertThrows(InvalidPolicyException.class, () -> policy.and(circuitBreaker));

        assertThat(exception).hasMessageContaining("circuit-breaker");
    }

    @ParameterizedTest
    @EnumSource(value = PatternKind.class, names = {"RETRY", "TIMEOUT"}, mode = EnumSource.Mode.EXCLUDE)
    void should_constructWithoutWarning_when_twoInstancesHaveTheSameKind(PatternKind kind) {
        var policy = Policy.compose(fakePattern(kind)).and(fakePattern(kind));

        assertThat(policy.warnings()).isEmpty();
    }

    @Test
    void should_runACustomPatternTwice_when_itIsRepeated() {
        var callOrder = new ArrayList<String>();
        var custom = recordingPattern(PatternKind.CUSTOM, callOrder);

        var policy = Policy.compose(custom).and(recordingPattern(PatternKind.RETRY, callOrder)).and(custom);
        policy.call(() -> "done");

        assertThat(callOrder).containsExactly("CUSTOM", "RETRY", "CUSTOM");
    }

    @Test
    void should_shareAnInstance_when_policiesAreDifferent() {
        var bulkhead = fakePattern(PatternKind.BULKHEAD);

        assertThatNoException().isThrownBy(() -> {
            Policy.compose(fakePattern(PatternKind.RETRY)).and(bulkhead);
            Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(bulkhead);
        });
    }

    @Test
    void should_keepTheGivenOrderWithinAKind_when_useOptimumOrderReceivesSeveralOfEach() {
        var callOrder = new ArrayList<String>();

        var policy = Policy.useOptimumOrder(
                namedPattern("bulkhead-1", PatternKind.BULKHEAD, callOrder),
                namedPattern("timeout-1", PatternKind.TIMEOUT, callOrder),
                namedPattern("limiter-1", PatternKind.RATE_LIMITER, callOrder),
                namedPattern("retry-1", PatternKind.RETRY, callOrder),
                namedPattern("bulkhead-2", PatternKind.BULKHEAD, callOrder),
                namedPattern("limiter-2", PatternKind.RATE_LIMITER, callOrder),
                namedPattern("timeout-2", PatternKind.TIMEOUT, callOrder));
        policy.call(() -> "done");

        assertThat(callOrder).containsExactly("retry-1", "limiter-1", "limiter-2", "timeout-1", "timeout-2",
                "bulkhead-1", "bulkhead-2");
    }

    @Test
    void should_warn_when_useOptimumOrderReceivesTwoTimeouts() {
        var policy = Policy.useOptimumOrder(
                fakePattern(PatternKind.TIMEOUT), fakePattern(PatternKind.RETRY), fakePattern(PatternKind.TIMEOUT));

        assertThat(policy.warnings()).singleElement()
                .extracting(PolicyValidationWarning::problem).asString().contains("Timeout directly wraps Timeout");
    }

    @Test
    void should_warnOnce_when_nestedPolicyStartsWithATimeoutAfterAnother() {
        var nested = Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(fakePattern(PatternKind.BULKHEAD));

        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT)).and(nested);

        assertThat(policy.warnings()).singleElement()
                .extracting(PolicyValidationWarning::problem).asString().contains("Timeout directly wraps Timeout");
    }

    @ParameterizedTest
    @EnumSource(value = PatternKind.class, names = {"RATE_LIMITER", "CIRCUIT_BREAKER", "CUSTOM"})
    void should_constructWithoutWarning_when_thereIsAPatternBetweenTwoTimeouts(PatternKind between) {
        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT))
                .and(fakePattern(between))
                .and(fakePattern(PatternKind.TIMEOUT));

        assertThat(policy.warnings()).isEmpty();
    }

    @Test
    void should_warnOnlyAboutTheRetry_when_itIsBetweenTwoTimeouts() {
        var policy = Policy.compose(fakePattern(PatternKind.TIMEOUT))
                .and(fakePattern(PatternKind.RETRY))
                .and(fakePattern(PatternKind.TIMEOUT));

        assertThat(policy.warnings()).singleElement()
                .extracting(PolicyValidationWarning::inner).isEqualTo(PatternKind.RETRY);
    }

    @Test
    void should_warn_when_useOptimumOrderReceivesTwoRetries() {
        var policy = Policy.useOptimumOrder(
                fakePattern(PatternKind.RETRY), fakePattern(PatternKind.TIMEOUT), fakePattern(PatternKind.RETRY));

        assertThat(policy.warnings()).singleElement()
                .extracting(PolicyValidationWarning::problem).asString().contains("Retry wraps Retry");
    }

    private static Retry retryWithDeadline() {
        return Retry.of("retry-under-test", RetryConfig.defaults().withOverallDeadline(Duration.ofSeconds(5)));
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
        return namedPattern(kind.name(), kind, callOrder);
    }

    private static Resilient namedPattern(String name, PatternKind kind, List<String> callOrder) {
        return new Resilient() {
            @Override
            public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
                callOrder.add(name);
                return operation.execute();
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

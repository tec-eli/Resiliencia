package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.ComposedOperation;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyComposedOperationTest {

    private final CapturingPattern pattern = new CapturingPattern();

    @Test
    void should_tellWhichPatternsAreFurtherIn_when_patternIsNotTheInnermost() {
        var policy = Policy.compose(Retry.of("retry")).and(pattern).and(new CapturingPattern())
                .and(Bulkhead.of("bulkhead", BulkheadConfig.of(1)));

        policy.call(() -> "value");

        assertThat(pattern.received).isInstanceOfSatisfying(ComposedOperation.class, composed -> {
            assertThat(composed.goesThrough(PatternKind.BULKHEAD)).isTrue();
            assertThat(composed.goesThrough(PatternKind.CUSTOM)).isTrue();
            assertThat(composed.goesThrough(PatternKind.RETRY)).isFalse();
        });
    }

    @Test
    void should_passTheOperationItself_when_patternIsTheInnermost() {
        Resilient.Operation<String, RuntimeException> operation = () -> "value";
        var policy = Policy.compose(Retry.of("retry")).and(pattern);

        policy.call(operation);

        assertThat(pattern.received).isSameAs(operation);
    }

    private static final class CapturingPattern extends Resilient {

        private Operation<?, ?> received;

        @Override
        public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
            received = operation;
            return operation.execute();
        }
    }
}

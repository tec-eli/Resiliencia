package io.github.teceli.resiliencia.core.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class ResilientOutcomeTest {

    private final Resilient passthrough = new Passthrough();

    @Test
    void should_returnSuccess_when_callReturnsValue() {
        assertThat(passthrough.outcome(() -> "done")).isEqualTo(new Outcome.Success<>("done"));
    }

    @Test
    void should_returnSuccessWithNull_when_callReturnsNull() {
        assertThat(passthrough.outcome(() -> null)).isEqualTo(new Outcome.Success<>(null));
    }

    @Test
    void should_returnFailureWithTheSameException_when_operationThrowsCheckedException() {
        var failure = new IOException("connection reset");

        var outcome = passthrough.outcome(() -> {
            throw failure;
        });

        assertThat(outcome).isEqualTo(new Outcome.Failure<>(failure));
    }

    @Test
    void should_returnFailureWithTheSameException_when_patternThrowsItsOwn() {
        var expired = new ResilientTimeoutException("orders", Duration.ofSeconds(1));

        var outcome = passthrough.outcome(() -> {
            throw expired;
        });

        assertThat(outcome).isEqualTo(new Outcome.Failure<>(expired));
    }

    @Test
    void should_throwNullPointerException_when_operationIsNull() {
        assertThatNullPointerException().isThrownBy(() -> passthrough.outcome(null));
    }

    @Test
    void should_propagateError_when_operationThrowsError() {
        assertThatExceptionOfType(StackOverflowError.class).isThrownBy(() -> passthrough.outcome(() -> {
            throw new StackOverflowError();
        }));
    }

    @Test
    void should_throwTheDeclaredCheckedException_when_operationFails() {
        var failure = new IOException("connection reset");

        try {
            passthrough.call(() -> readFrom(failure));
        } catch (IOException e) {
            assertThat(e).isSameAs(failure);
            return;
        }
        throw new AssertionError("the IOException must reach the caller");
    }

    private static String readFrom(IOException failure) throws IOException {
        throw failure;
    }

    private static final class Passthrough extends Resilient {

        @Override
        public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
            return operation.execute();
        }
    }
}

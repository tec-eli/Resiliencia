package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import org.assertj.core.api.AbstractAssert;
import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.Assertions;

import java.time.Duration;
import java.util.Objects;

/**
 * AssertJ assertions for {@link Outcome}. Obtain via
 * {@link ResilienciaAssertions#assertThat(Outcome)}.
 */
public final class OutcomeAssert<T> extends AbstractAssert<OutcomeAssert<T>, Outcome<T>> {

    OutcomeAssert(Outcome<T> actual) {
        super(actual, OutcomeAssert.class);
    }

    /**
     * Verifies that the operation returned a value.
     */
    public OutcomeAssert<T> isSuccess() {
        isNotNull();
        if (!(actual instanceof Outcome.Success<T>)) {
            failWithMessage("Expected outcome to be Success but was <%s>", actual);
        }
        return this;
    }

    /**
     * Verifies that the operation returned the given value, which can be {@code null}.
     */
    public OutcomeAssert<T> hasValue(T expected) {
        isSuccess();
        var value = ((Outcome.Success<T>) actual).value();
        if (!Objects.equals(value, expected)) {
            failWithMessage("Expected Success value <%s> but was <%s>", expected, value);
        }
        return this;
    }

    /**
     * Verifies that the call failed.
     */
    public OutcomeAssert<T> isFailure() {
        isNotNull();
        if (!(actual instanceof Outcome.Failure<T>)) {
            failWithMessage("Expected outcome to be Failure but was <%s>", actual);
        }
        return this;
    }

    /**
     * Verifies that the call failed with an exception of the given type or a subtype.
     */
    public OutcomeAssert<T> hasFailureOfType(Class<? extends Throwable> type) {
        isFailure();
        var cause = ((Outcome.Failure<T>) actual).cause();
        if (!type.isInstance(cause)) {
            failWithMessage("Expected failure cause of type <%s> but was <%s>", type.getName(), cause);
        }
        return this;
    }

    /**
     * Switch to standard AssertJ throwable assertions on the failure cause for further chaining.
     */
    public AbstractThrowableAssert<?, ? extends Throwable> failureCause() {
        isFailure();
        return Assertions.assertThat(((Outcome.Failure<T>) actual).cause());
    }

    /**
     * Verifies that the outcome is a Failure caused by an expired deadline.
     */
    public OutcomeAssert<T> isTimedOut() {
        return hasFailureOfType(ResilientTimeoutException.class);
    }

    /**
     * Verifies that the outcome is a Failure caused by an expired deadline of the given duration.
     */
    public OutcomeAssert<T> isTimedOutAfter(Duration timeout) {
        isTimedOut();
        var actualTimeout = ((ResilientTimeoutException) ((Outcome.Failure<T>) actual).cause()).timeout();
        if (!actualTimeout.equals(timeout)) {
            failWithMessage("Expected a timeout after <%s> but was after <%s>", timeout, actualTimeout);
        }
        return this;
    }
}

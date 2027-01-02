package io.github.teceli.resiliencia.core.api;

import java.util.Objects;
import java.util.function.Function;

/**
 * The result of a protected operation, as a value. It is either a {@link Success} or a
 * {@link Failure}, so a {@code switch} over it is exhaustive.
 */
public sealed interface Outcome<T> {
    /**
     * The operation returned a value. {@code value} can be {@code null}: an operation that
     * returns nothing useful still succeeded.
     */
    record Success<T>(T value) implements Outcome<T> {}

    /**
     * The call failed. {@code cause} is exactly what {@code call()} would have thrown, never
     * {@code null}: the failure of the operation, or a {@link ResilientException} if a pattern
     * rejected the call, a deadline expired or the call was cancelled.
     */
    record Failure<T>(Throwable cause) implements Outcome<T> {
        /**
         * A failure with the given cause.
         *
         * @throws NullPointerException if the cause is null
         */
        public Failure {
            Objects.requireNonNull(cause, "cause must not be null");
        }
    }

    /**
     * Turn either result into a single value.
     */
    default <U> U fold(Function<? super T, ? extends U> onSuccess,
                       Function<? super Throwable, ? extends U> onFailure) {
        return switch (this) {
            case Success<T>(T value) -> onSuccess.apply(value);
            case Failure<T>(Throwable cause) -> onFailure.apply(cause);
        };
    }
}

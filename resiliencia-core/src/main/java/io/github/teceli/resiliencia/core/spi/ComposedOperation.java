package io.github.teceli.resiliencia.core.spi;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient.Operation;

/**
 * An operation that is the next pattern of a composition instead of the code to protect. Whatever
 * composes patterns passes one to each pattern that has another one inside.
 *
 * <p>It lets a pattern tell apart two operations that would otherwise look the same: running the next
 * pattern, which has no effects by itself, and running code of the user, which may have them.
 *
 * @param <T> the type of the result
 * @param <X> the checked exception it can throw, or {@code RuntimeException} if none
 */
public interface ComposedOperation<T, X extends Exception> extends Operation<T, X> {

    /**
     * Whether the call still goes through a pattern of this kind before it reaches the code to protect.
     */
    boolean goesThrough(PatternKind kind);
}

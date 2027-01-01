package io.github.teceli.resiliencia.core.api;

import io.github.teceli.resiliencia.core.internal.AsyncThreadNaming;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Base class of every resilience pattern. A pattern only implements {@link #call}; the other ways
 * to run an operation are built on it, so they can never report the same failure differently.
 *
 * <p>The result type belongs to each call, so one instance can protect operations with different
 * result types.
 *
 * <p>If the operation fails, its exception reaches the caller unchanged. A pattern throws an
 * exception of its own, a {@link ResilientException}, only when it decides something: it rejects
 * the call, a deadline expires or the call is cancelled.
 */
public abstract class Resilient {

    /**
     * Run the operation on the calling thread.
     *
     * @param <T> the type of the result
     * @param <X> the checked exception the operation can throw, or {@code RuntimeException} if none
     * @return the value returned by the operation, which can be {@code null}
     * @throws X                    if the operation fails, the same exception it threw
     * @throws RejectedException    if the call was rejected, so the operation never ran
     * @throws CancelledException   if the thread is interrupted before or during the call. The
     *                              interrupt flag is left set
     * @throws NullPointerException if the operation is null, before the pattern does anything
     */
    public abstract <T, X extends Exception> T call(Operation<T, X> operation) throws X;

    /**
     * Same as {@link #call}, for an operation that returns nothing, such as sending a message.
     *
     * @param <X> the checked exception the operation can throw, or {@code RuntimeException} if none
     * @throws X                    if the operation fails, the same exception it threw
     * @throws RejectedException    if the call was rejected, so the operation never ran
     * @throws CancelledException   if the thread is interrupted before or during the call. The
     *                              interrupt flag is left set
     * @throws NullPointerException if the operation is null, before the pattern does anything
     */
    public final <X extends Exception> void run(VoidOperation<X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        this.<Void, X>call(() -> {
            operation.execute();
            return null;
        });
    }

    /**
     * Same as {@link #call}, but returns the result as a value. Every {@code Exception} becomes a
     * {@link Outcome.Failure} with exactly what {@link #call} would have thrown.
     *
     * <p>An {@code Error} thrown by the operation is not captured: a fatal condition of the JVM is
     * not a result that the caller can recover from.
     *
     * @throws NullPointerException if the operation is null, which is a mistake in the code and not a
     *                              failure of the operation
     */
    public final <T, X extends Exception> Outcome<T> outcome(Operation<T, X> operation) {
        Objects.requireNonNull(operation, "operation must not be null");
        try {
            return new Outcome.Success<>(call(operation));
        } catch (Exception e) {
            return new Outcome.Failure<>(e);
        }
    }

    /**
     * Same as {@link #call}, but on a new virtual thread. The future completes with the value, or
     * exceptionally with whatever {@link #call} throws.
     *
     * <p>Cancelling the future interrupts that thread, so the cancellation reaches whichever
     * pattern or operation is blocking it. Completing the future in any other way, for example with
     * {@code orTimeout}, does not stop the operation.
     *
     * <p>If the operation throws an {@code Error}, the future fails with it, so nobody is left
     * waiting, and it is also rethrown on the virtual thread. The same applies to any other
     * {@code Throwable} that is not an {@code Exception}.
     *
     * <p>Since the operation runs on another thread, it does not see the {@code ThreadLocal} values of
     * the caller.
     *
     * @throws NullPointerException if the operation is null
     */
    public final <T, X extends Exception> CompletableFuture<T> callAsync(Operation<T, X> operation) {
        Objects.requireNonNull(operation, "operation must not be null");
        var future = new CompletableFuture<T>();
        var worker = Thread.ofVirtual().name(AsyncThreadNaming.next()).start(() -> {
            try {
                future.complete(call(operation));
            } catch (Exception e) {
                future.completeExceptionally(e);
            } catch (Throwable e) {
                future.completeExceptionally(e);
                throw e;
            }
        });
        future.whenComplete((result, error) -> {
            if (future.isCancelled()) {
                worker.interrupt();
            }
        });
        return future;
    }

    /**
     * A label for the type of this pattern, such as "retry" or "circuit-breaker", used in events
     * and logs. Default: "custom".
     */
    public String patternName() {
        return "custom";
    }

    /**
     * The kind of this pattern, which Policy uses to validate the order of a chain. Default:
     * {@link PatternKind#CUSTOM}, about which nothing is assumed.
     */
    public PatternKind patternKind() {
        return PatternKind.CUSTOM;
    }

    /**
     * Whether this pattern retries and has a limit for all its attempts together. Policy only asks it of
     * a pattern of kind {@link PatternKind#RETRY}, to decide whether a Timeout around it deserves a
     * warning. Default: false, which is also what a Timeout returns.
     */
    public boolean hasOwnDeadline() {
        return false;
    }

    /**
     * The code to protect.
     *
     * @param <T> the type of the result
     * @param <X> the checked exception it can throw, or {@code RuntimeException} if none
     */
    @FunctionalInterface
    public interface Operation<T, X extends Exception> {
        /**
         * Runs the operation.
         *
         * @return its result, which can be {@code null}
         * @throws X if it fails
         */
        T execute() throws X;
    }

    /**
     * The code to protect, when it returns nothing.
     *
     * @param <X> the checked exception it can throw, or {@code RuntimeException} if none
     */
    @FunctionalInterface
    public interface VoidOperation<X extends Exception> {
        /**
         * Runs the operation.
         *
         * @throws X if it fails
         */
        void execute() throws X;
    }
}

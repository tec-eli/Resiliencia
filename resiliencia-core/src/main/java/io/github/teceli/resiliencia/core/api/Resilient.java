package io.github.teceli.resiliencia.core.api;

import io.github.teceli.resiliencia.core.internal.AsyncThreadNaming;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Base interface for all resilience patterns.
 * Patterns implement this to provide call execution with resilience guarantees.
 * The result type belongs to each call, so one instance can protect operations with different result types.
 */
public interface Resilient {
    /**
     * Run the operation on the calling thread.
     *
     * <p>If the operation fails, its exception reaches the caller unchanged. A pattern throws an
     * exception of its own, a {@link ResilientException}, only when it decides something: it rejects
     * the call, a deadline expires or the call is cancelled.
     *
     * @param <T> the type of the result
     * @param <X> the checked exception the operation can throw, or {@code RuntimeException} if none
     * @return the value returned by the operation, which can be {@code null}
     * @throws X                  if the operation fails, the same exception it threw
     * @throws RejectedException  if the call was rejected, so the operation never ran
     * @throws CancelledException if the thread is interrupted during the call. The interrupt flag is
     *                            left set
     */
    <T, X extends Exception> T call(Operation<T, X> operation) throws X;

    /**
     * Same as {@link #call}, but returns the result as a value instead of throwing. An {@code Error}
     * thrown by the operation is not captured: a fatal condition of the JVM is not a result that the
     * caller can recover from.
     */
    default <T, X extends Exception> Outcome<T> outcome(Operation<T, X> operation) {
        try {
            return new Outcome.Success<>(call(operation));
        } catch (ResilientTimeoutException e) {
            return new Outcome.TimedOut<>(e.timeout());
        } catch (Exception e) {
            return new Outcome.Failure<>(e);
        }
    }

    /**
     * Execute an operation asynchronously on a new virtual thread and return a handle to its
     * result. The future completes with the value of {@link #call}, or exceptionally with
     * whatever {@link #call} throws. If {@link #call} lets an {@code Error} propagate, the future
     * is still completed exceptionally with it (so a waiter on the future is not left hanging),
     * but the {@code Error} is also rethrown on the worker thread afterward — it is never treated
     * as a recoverable business outcome.
     *
     * Cancelling the returned future interrupts the virtual thread, so cancellation propagates
     * through whichever pattern is currently blocking — a Timeout wait, a Retry backoff, a
     * Bulkhead or RateLimiter permit wait — including across a full Policy chain.
     */
    default <T, X extends Exception> CompletableFuture<T> callAsync(Operation<T, X> operation) {
        Objects.requireNonNull(operation, "operation must not be null");
        var future = new CompletableFuture<T>();
        var worker = Thread.ofVirtual().name(AsyncThreadNaming.next()).start(() -> {
            try {
                future.complete(call(operation));
            } catch (Exception e) {
                future.completeExceptionally(e);
            } catch (Error e) {
                // Not treated as a business outcome: the future is still completed so any waiter
                // is unblocked, but the Error is rethrown afterward instead of being silently
                // absorbed, so it still propagates uncaught on this worker thread.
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
     * The name of this pattern, e.g. "retry", "timeout", "circuit-breaker".
     * Used for identification (e.g. by Policy) without coupling to concrete pattern types.
     * Defaults to "custom" for user-defined Resilient implementations.
     */
    default String patternName() {
        return "custom";
    }

    /**
     * The kind of this pattern, used for internal comparisons (e.g. Policy order validation).
     * Unlike {@link #patternName()}, which is a free-form observability label, this is a closed
     * enum the library can reason about exhaustively.
     * Defaults to {@link PatternKind#CUSTOM} for user-defined Resilient implementations.
     */
    default PatternKind patternKind() {
        return PatternKind.CUSTOM;
    }

    /**
     * Whether this pattern already enforces its own upper bound on total duration, independent
     * of any outer Timeout. Used by Policy to decide whether a Timeout-wraps-Retry ordering
     * warning still applies. Defaults to false for user-defined Resilient implementations.
     */
    default boolean hasOwnDeadline() {
        return false;
    }

    /**
     * The code to protect.
     *
     * @param <T> the type of the result
     * @param <X> the checked exception it can throw, or {@code RuntimeException} if none
     */
    @FunctionalInterface
    interface Operation<T, X extends Exception> {
        T execute() throws X;
    }
}

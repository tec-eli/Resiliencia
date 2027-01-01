package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.api.CancelledException;

/**
 * How the patterns treat a failed attempt: a cancellation always becomes a
 * {@link CancelledException}, and anything else reaches the caller unchanged.
 */
public final class Failures {

    private Failures() {
    }

    /**
     * Stops a call whose thread is already interrupted, before the pattern does anything.
     */
    public static void throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancelledException("Interrupted before the call started");
        }
    }

    /**
     * The exception for a pattern that was interrupted while it waited. Sets the interrupt flag
     * again, which {@code InterruptedException} clears.
     *
     * @param awaited what the pattern was waiting for
     */
    public static CancelledException cancelledWhileWaiting(String awaited) {
        Thread.currentThread().interrupt();
        return new CancelledException("Interrupted while waiting for " + awaited);
    }

    /**
     * Whether the operation failed because the thread was interrupted. Leaves the interrupt flag set
     * if so. An interrupt sent by an expired deadline counts too: only {@link DeadlineScope} can tell
     * them apart.
     */
    public static boolean isInterruption(Exception failure) {
        if (failure instanceof InterruptedException || failure instanceof CancelledException) {
            Thread.currentThread().interrupt();
            return true;
        }
        return Thread.currentThread().isInterrupted();
    }

    /**
     * The exception that reports the interruption of an operation. One thrown by an inner layer is
     * kept as it is.
     */
    public static CancelledException cancelled(Exception failure) {
        return failure instanceof CancelledException cancelled
                ? cancelled
                : new CancelledException("Interrupted while the operation was running", failure);
    }

    /**
     * Throws a {@link CancelledException} if the operation failed because the thread was interrupted.
     */
    public static void throwIfInterruption(Exception failure) {
        if (isInterruption(failure)) {
            throw cancelled(failure);
        }
    }

    /**
     * A failure caught earlier, or on another thread, typed again as what the operation declares.
     *
     * @param <X> the checked exception declared by the operation that threw the failure
     */
    @SuppressWarnings("unchecked") // The operation can only have thrown X or an unchecked exception
    public static <X extends Exception> X asDeclared(Exception failure) {
        return (X) failure;
    }

    /**
     * Throws something caught on another thread exactly as it was, even if the code that runs it can't
     * declare it, such as a direct subclass of {@code Throwable} thrown from another language.
     *
     * @return never; it lets the caller write {@code throw}, so the compiler knows that the call ends there
     */
    @SuppressWarnings("unchecked") // Not checked at run time, which is what lets any Throwable through
    public static <E extends Throwable> RuntimeException rethrow(Throwable thrown) throws E {
        throw (E) thrown;
    }
}

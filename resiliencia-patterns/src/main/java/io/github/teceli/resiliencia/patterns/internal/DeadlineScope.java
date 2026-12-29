package io.github.teceli.resiliencia.patterns.internal;

/**
 * Tells an interruption caused by an expired deadline apart from a cancellation by the caller. Both
 * reach the running thread as the same interrupt flag, but only the first one says something about
 * the health of the operation.
 *
 * Each scope belongs to one timed call and keeps the scope it was created in as its parent, so an
 * outer deadline is still visible from a thread started by an inner one.
 */
public final class DeadlineScope {

    private static final ThreadLocal<DeadlineScope> CURRENT = new ThreadLocal<>();

    private final DeadlineScope parent;
    private volatile boolean expired;

    private DeadlineScope(DeadlineScope parent) {
        this.parent = parent;
    }

    /** A new scope nested in the calling thread's scope, if it has one. */
    public static DeadlineScope create() {
        return new DeadlineScope(CURRENT.get());
    }

    /**
     * Makes this the calling thread's scope. There is no matching exit: the thread must be
     * dedicated to the timed call and end with it.
     */
    public void enter() {
        CURRENT.set(this);
    }

    /** Marks the deadline as passed. Must happen before they interrupt, it explains. */
    public void expire() {
        expired = true;
    }

    /** Whether any deadline enclosing the calling thread has expired. */
    public static boolean isExpired() {
        for (var scope = CURRENT.get(); scope != null; scope = scope.parent) {
            if (scope.expired) {
                return true;
            }
        }
        return false;
    }
}

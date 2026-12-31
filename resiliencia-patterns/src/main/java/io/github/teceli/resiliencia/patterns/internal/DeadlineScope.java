package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient.Operation;

import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * What the layers inside a timed call need to know about its deadline.
 *
 * It tells an interruption caused by an expired deadline apart from a cancellation by the caller. Both
 * reach the running thread as the same interrupt flag, but only the first one says something about
 * the health of the operation.
 *
 * It also decides whether a deadline expired before the operation got a permit to run. Taking the
 * permit and expiring exclude each other, so an operation reported as rejected never runs later.
 *
 * Each scope keeps the one it was created in as its parent, so an outer deadline is still visible from
 * a thread started by an inner one.
 */
public final class DeadlineScope {

    private static final ThreadLocal<DeadlineScope> CURRENT = new ThreadLocal<>();

    private final DeadlineScope parent;
    /**
     * Whether this scope is an operation that holds a permit, and not a deadline. A wait inside it is
     * part of that operation, so the deadlines further out do not end it.
     */
    private final boolean operation;
    /** Shared by nested scopes, because one permit counts for all of them at once. */
    private final ReentrantLock lock;
    private volatile boolean expired;

    // Guarded by the lock.
    private boolean started;
    private boolean rejected;
    private PermitWait wait;

    private DeadlineScope(DeadlineScope parent, boolean operation) {
        this.parent = parent;
        this.operation = operation;
        this.lock = parent != null ? parent.lock : new ReentrantLock();
    }

    /** A new scope nested in the calling thread's scope, if it has one. */
    public static DeadlineScope create() {
        return new DeadlineScope(CURRENT.get(), false);
    }

    /**
     * Makes this the calling thread's scope. There is no matching exit: the thread must be
     * dedicated to the timed call and end with it.
     */
    public void enter() {
        CURRENT.set(this);
    }

    /**
     * Marks the deadline as passed and ends the wait for a permit inside it, if there is one. Must
     * happen before the thread is interrupted, because it explains that interruption.
     *
     * @return the rejection to report if the operation was still waiting for its first permit, or empty
     *         if it ran or may have run
     */
    public Optional<RejectedException> expire() {
        lock.lock();
        try {
            expired = true;
            if (wait == null) {
                return Optional.empty();
            }
            if (!wait.ended) {
                wait.ended = true;
                wait.thread.interrupt();
            }
            if (started) {
                return Optional.empty();
            }
            rejected = true;
            return Optional.of(wait.rejection.get());
        } finally {
            lock.unlock();
        }
    }

    /** Whether the deadline passed before the operation got a permit, so it was reported as rejected. */
    public boolean isRejected() {
        lock.lock();
        try {
            return rejected;
        } finally {
            lock.unlock();
        }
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

    /**
     * Records that the operation got a permit without waiting.
     *
     * @return whether it can run. If not, the permit must be given back
     */
    public static boolean tryStart() {
        var scope = CURRENT.get();
        if (scope == null) {
            return true;
        }
        scope.lock.lock();
        try {
            return scope.start();
        } finally {
            scope.lock.unlock();
        }
    }

    /**
     * Announces that the calling thread is about to wait for a permit, until {@link PermitWait#finish}.
     *
     * @param rejection what to report if a deadline passes during the wait
     */
    public static PermitWait startWaiting(Supplier<? extends RejectedException> rejection) {
        var scope = CURRENT.get();
        var wait = new PermitWait(scope, rejection);
        if (scope != null) {
            scope.lock.lock();
            try {
                scope.replaceWait(null, wait);
            } finally {
                scope.lock.unlock();
            }
        }
        return wait;
    }

    /**
     * Runs an operation that holds a permit, so the waits inside it belong to an operation in progress.
     */
    public static <T, X extends Exception> T runWithPermit(Operation<T, X> operation) throws X {
        var scope = CURRENT.get();
        if (scope == null) {
            return operation.execute();
        }
        CURRENT.set(new DeadlineScope(scope, true));
        try {
            return operation.execute();
        } finally {
            CURRENT.set(scope);
        }
    }

    /** Whether the operation can run. If so, it counts as started for every deadline around it. */
    private boolean start() {
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            if (scope.rejected) {
                return false;
            }
        }
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            scope.started = true;
        }
        return true;
    }

    private void replaceWait(PermitWait expected, PermitWait replacement) {
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            if (expected == null || scope.wait == expected) {
                scope.wait = replacement;
            }
        }
    }

    /** One wait for a permit, which an expired deadline can end. */
    public static final class PermitWait {

        private final DeadlineScope scope;
        private final Supplier<? extends RejectedException> rejection;
        private final Thread thread = Thread.currentThread();
        private boolean ended;

        private PermitWait(DeadlineScope scope, Supplier<? extends RejectedException> rejection) {
            this.scope = scope;
            this.rejection = rejection;
        }

        /**
         * Must be called once, on the thread that waited.
         *
         * @param acquired whether it got a permit
         * @return whether the operation can run. If not, a permit it got must be given back
         */
        public boolean finish(boolean acquired) {
            if (scope == null) {
                return acquired;
            }
            scope.lock.lock();
            try {
                scope.replaceWait(this, null);
                if (ended) {
                    // The interruption only ended the wait. It does not cancel anything else.
                    Thread.interrupted();
                    return false;
                }
                return acquired && scope.start();
            } finally {
                scope.lock.unlock();
            }
        }

        /** Whether an expired deadline ended the wait. Only meaningful after {@link #finish}. */
        public boolean endedByDeadline() {
            return ended;
        }
    }
}

package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient.Operation;
import io.github.teceli.resiliencia.core.spi.ComposedOperation;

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
 * permit and expiring exclude each other, so an operation reported as rejected never runs later. That
 * is only known for composed patterns. Any other operation is code of the user, which may already have
 * done something before it waits for a permit, so it counts as started from the beginning.
 *
 * Each scope keeps the one it was created in as its parent, so an outer deadline is still visible from
 * a thread started by an inner one.
 */
public final class DeadlineScope {

    private static final ThreadLocal<DeadlineScope> CURRENT = new ThreadLocal<>();

    private final DeadlineScope parent;
    /**
     * Whether this scope is an operation in progress, and not a deadline. A wait inside it is part of
     * that operation, so the deadlines further out do not end it.
     */
    private final boolean operation;
    /**
     * Whether a rejected wait inside this scope ends the whole call. A custom pattern further in could catch
     * the rejection and do something else, so then it is not known.
     */
    private final boolean endsWhenRejected;
    /** Shared by nested scopes, because one permit counts for all of them at once. */
    private final ReentrantLock lock;
    private volatile boolean expired;

    // Guarded by the lock.
    private boolean started;
    private RejectedException rejection;
    private PermitWait wait;
    /** The last wait that ended without a permit, while its rejection is still on its way to the caller. */
    private PermitWait rejectedWait;

    private DeadlineScope(DeadlineScope parent, boolean operation, boolean endsWhenRejected) {
        this.parent = parent;
        this.operation = operation;
        this.endsWhenRejected = endsWhenRejected;
        this.lock = parent != null ? parent.lock : new ReentrantLock();
    }

    /**
     * A new scope nested in the calling thread's scope, if it has one.
     *
     * @param operation what the deadline limits
     */
    public static DeadlineScope create(Operation<?, ?> operation) {
        var endsWhenRejected = operation instanceof ComposedOperation<?, ?> composed
                && !composed.goesThrough(PatternKind.CUSTOM);
        return new DeadlineScope(CURRENT.get(), false, endsWhenRejected);
    }

    /**
     * Makes this the calling thread's scope, until {@link #leave}. The thread must be dedicated to the timed
     * call, because leaving does not bring back a scope it had before.
     */
    public void enter() {
        CURRENT.set(this);
    }

    /** Leaves the calling thread without a scope. */
    public static void leave() {
        CURRENT.remove();
    }

    /**
     * Marks the deadline as passed and ends the wait for a permit inside it, if there is one. Must
     * happen before the thread is interrupted, because it explains that interruption.
     *
     * <p>A wait that ended without a permit just before the deadline counts too, because its rejection may
     * not have reached the caller yet. Calling this again returns the same result.
     *
     * @return the rejection to report if the operation never got its first permit, or empty if it ran or
     *         may have run
     */
    public Optional<RejectedException> expire() {
        lock.lock();
        try {
            expired = true;
            if (wait != null) {
                wait.end();
                rejectUnstarted(wait);
            } else if (rejection == null && rejectedWait != null) {
                rejectUnstarted(rejectedWait);
            }
            return Optional.ofNullable(rejection);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records the rejection in this scope and in the ones inside it, unless the operation ran in them.
     * The deadlines further in have not passed, but their call ends for the same reason.
     */
    private void rejectUnstarted(PermitWait ended) {
        var reported = ended.rejection.get();
        for (var scope = ended.scope; scope != parent; scope = scope.parent) {
            if (!scope.started) {
                scope.rejection = reported;
            }
        }
    }

    /**
     * The rejection to report if this deadline, or one further out, passed before the operation got a
     * permit.
     */
    public Optional<RejectedException> rejection() {
        lock.lock();
        try {
            return Optional.ofNullable(rejection);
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
     * Records that a call got a permit without waiting.
     *
     * @param operation what the permit is for
     * @return whether it can run. If not, the permit must be given back
     */
    public static boolean tryStart(Operation<?, ?> operation) {
        var scope = CURRENT.get();
        if (scope == null) {
            return true;
        }
        scope.lock.lock();
        try {
            return scope.start(operation);
        } finally {
            scope.lock.unlock();
        }
    }

    /**
     * Records that the call goes on after a rejected wait, for example to try again. A deadline that passes
     * from now on did not pass because of that rejection.
     */
    public static void continueAfterRejection() {
        var scope = CURRENT.get();
        if (scope == null) {
            return;
        }
        scope.lock.lock();
        try {
            scope.replaceRejectedWait(null);
        } finally {
            scope.lock.unlock();
        }
    }

    /**
     * Announces that the calling thread is about to wait for a permit, until {@link PermitWait#finish}.
     *
     * @param operation what the permit is for
     * @param rejection what to report if a deadline passes during the wait
     */
    public static PermitWait startWaiting(Operation<?, ?> operation, Supplier<? extends RejectedException> rejection) {
        var scope = CURRENT.get();
        var wait = new PermitWait(scope, operation, rejection);
        if (scope != null) {
            scope.lock.lock();
            try {
                if (scope.isExpiredBeforeStart()) {
                    // The deadline passed between two waits, so it could not end this one.
                    wait.end();
                }
                scope.replaceWait(null, wait);
            } finally {
                scope.lock.unlock();
            }
        }
        return wait;
    }

    /**
     * Runs an operation. Unless it still needs a permit, it counts as started, and the waits inside it
     * belong to an operation in progress.
     */
    public static <T, X extends Exception> T run(Operation<T, X> operation) throws X {
        var scope = CURRENT.get();
        if (scope == null || needsPermit(operation)) {
            return operation.execute();
        }
        scope.markStarted();
        CURRENT.set(new DeadlineScope(scope, true, false));
        try {
            return operation.execute();
        } finally {
            CURRENT.set(scope);
        }
    }

    /**
     * Whether a pattern further in still has to grant a permit before the code to protect runs.
     */
    private static boolean needsPermit(Operation<?, ?> operation) {
        return operation instanceof ComposedOperation<?, ?> composed
                && (composed.goesThrough(PatternKind.BULKHEAD) || composed.goesThrough(PatternKind.RATE_LIMITER));
    }

    /**
     * Whether a call that got a permit can go on. If it was the last permit it needs, it counts as
     * started for every deadline around it.
     */
    private boolean start(Operation<?, ?> operation) {
        if (isExpiredBeforeStart()) {
            return false;
        }
        if (!needsPermit(operation)) {
            markStarted();
        }
        return true;
    }

    /** Whether a deadline passed around a call that still needs a permit, so it must not go on. */
    private boolean isExpiredBeforeStart() {
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            if (scope.expired) {
                return true;
            }
        }
        return false;
    }

    private void markStarted() {
        lock.lock();
        try {
            for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
                scope.started = true;
            }
        } finally {
            lock.unlock();
        }
    }

    private void replaceWait(PermitWait expected, PermitWait replacement) {
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            if (expected == null || scope.wait == expected) {
                scope.wait = replacement;
            }
        }
    }

    private void replaceRejectedWait(PermitWait replacement) {
        for (var scope = this; scope != null && !scope.operation; scope = scope.parent) {
            scope.rejectedWait = scope.endsWhenRejected ? replacement : null;
        }
    }

    /** One wait for a permit, which an expired deadline can end. */
    public static final class PermitWait {

        private final DeadlineScope scope;
        private final Operation<?, ?> operation;
        private final Supplier<? extends RejectedException> rejection;
        private final Thread thread = Thread.currentThread();
        private boolean ended;

        private PermitWait(DeadlineScope scope, Operation<?, ?> operation,
                           Supplier<? extends RejectedException> rejection) {
            this.scope = scope;
            this.operation = operation;
            this.rejection = rejection;
        }

        private void end() {
            if (!ended) {
                ended = true;
                thread.interrupt();
            }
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
                if (!acquired) {
                    scope.replaceRejectedWait(this);
                    return false;
                }
                return scope.start(operation);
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

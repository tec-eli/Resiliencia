package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient.Operation;
import io.github.teceli.resiliencia.core.spi.ComposedOperation;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DeadlineScopeTest {

    private static final int ROUNDS = 20_000;
    private static final Operation<String, RuntimeException> OPERATION = () -> "done";

    @Test
    void should_neverBothRejectAndStart_when_permitArrivesAsTheDeadlineExpires() throws InterruptedException {
        var rejections = new AtomicInteger();
        var starts = new AtomicInteger();

        for (int round = 0; round < ROUNDS; round++) {
            var permits = new Semaphore(0);
            var waiting = new Semaphore(0);
            var scope = DeadlineScope.create(OPERATION);
            var started = new AtomicBoolean();
            var interrupted = new AtomicBoolean();
            var worker = Thread.ofVirtual().start(() -> {
                scope.enter();
                started.set(waitForPermit(permits, waiting));
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            waiting.acquire();
            var releaser = Thread.ofVirtual().start(permits::release);

            var rejected = scope.expire().isPresent();

            worker.join();
            releaser.join();
            assertThat(started.get()).isNotEqualTo(rejected);
            assertThat(scope.rejection().isPresent()).isEqualTo(rejected);
            assertThat(interrupted).isFalse();
            (rejected ? rejections : starts).incrementAndGet();
        }

        assertThat(rejections.get() + starts.get()).isEqualTo(ROUNDS);
    }

    @Test
    void should_refuseToStart_when_theDeadlineAlreadyReportedARejection() throws InterruptedException {
        var scope = DeadlineScope.create(OPERATION);
        var waiting = new Semaphore(0);
        var secondStarted = new AtomicBoolean(true);
        var worker = Thread.ofVirtual().start(() -> {
            scope.enter();
            waitForPermit(new Semaphore(0), waiting);
            secondStarted.set(DeadlineScope.tryStart(OPERATION));
        });
        waiting.acquire();

        var rejection = scope.expire();

        worker.join();
        assertThat(rejection).containsInstanceOf(BulkheadFullException.class);
        assertThat(secondStarted).isFalse();
    }

    @Test
    void should_refuseToStart_when_theDeadlinePassedBetweenTwoWaits() throws InterruptedException {
        var scope = DeadlineScope.create(OPERATION);
        var started = new AtomicBoolean(true);
        var waited = new AtomicBoolean(true);
        var interrupted = new AtomicBoolean(true);

        var rejection = scope.expire();

        var worker = Thread.ofVirtual().start(() -> {
            scope.enter();
            started.set(DeadlineScope.tryStart(OPERATION));
            waited.set(waitForPermit(new Semaphore(0), new Semaphore(0)));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
        assertThat(rejection).isEmpty();
        assertThat(started).isFalse();
        assertThat(waited).isFalse();
        assertThat(interrupted).isFalse();
    }

    @Test
    void should_reportNoRejection_when_nothingWaitsForAPermit() {
        var scope = DeadlineScope.create(OPERATION);

        assertThat(scope.expire()).isEmpty();
        assertThat(scope.rejection()).isEmpty();
    }

    @Test
    void should_reportTheSameRejection_when_theDeadlinePassesRightAfterARejectedWait() throws InterruptedException {
        var scope = DeadlineScope.create(composedWith(PatternKind.BULKHEAD));

        runIn(scope, DeadlineScopeTest::rejectedWait);

        var rejection = scope.expire();
        assertThat(rejection).containsInstanceOf(BulkheadFullException.class);
        assertThat(scope.expire()).isEqualTo(rejection);
    }

    @Test
    void should_reportNoRejection_when_theCallContinuedAfterARejectedWait() throws InterruptedException {
        var scope = DeadlineScope.create(composedWith(PatternKind.BULKHEAD));

        runIn(scope, () -> {
            rejectedWait();
            DeadlineScope.continueAfterRejection();
        });

        assertThat(scope.expire()).isEmpty();
    }

    @Test
    void should_reportNoRejection_when_aCustomPatternCouldHaveHandledTheRejectedWait() throws InterruptedException {
        var scope = DeadlineScope.create(composedWith(PatternKind.CUSTOM));

        runIn(scope, DeadlineScopeTest::rejectedWait);

        assertThat(scope.expire()).isEmpty();
    }

    @Test
    void should_reportNoRejection_when_theOperationRanBeforeTheRejectedWait() throws InterruptedException {
        var scope = DeadlineScope.create(composedWith(PatternKind.BULKHEAD));

        runIn(scope, () -> {
            DeadlineScope.tryStart(OPERATION);
            rejectedWait();
        });

        assertThat(scope.expire()).isEmpty();
    }

    private static void runIn(DeadlineScope scope, Runnable action) throws InterruptedException {
        var worker = Thread.ofVirtual().start(() -> {
            scope.enter();
            action.run();
        });
        assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
    }

    private static void rejectedWait() {
        DeadlineScope.startWaiting(OPERATION, () -> new BulkheadFullException("bulkhead", 1, Duration.ofMillis(1)))
                .finish(false);
    }

    private static ComposedOperation<String, RuntimeException> composedWith(PatternKind inner) {
        return new ComposedOperation<>() {
            @Override
            public String execute() {
                return "done";
            }

            @Override
            public boolean goesThrough(PatternKind kind) {
                return kind == inner;
            }
        };
    }

    private static boolean waitForPermit(Semaphore permits, Semaphore waiting) {
        var wait = DeadlineScope.startWaiting(OPERATION,
                () -> new BulkheadFullException("bulkhead", 1, Duration.ofMinutes(1)));
        waiting.release();
        var acquired = false;
        try {
            acquired = permits.tryAcquire(1, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            assertThat(wait.finish(false)).isFalse();
            assertThat(wait.endedByDeadline()).isTrue();
            return false;
        }
        return wait.finish(acquired);
    }
}

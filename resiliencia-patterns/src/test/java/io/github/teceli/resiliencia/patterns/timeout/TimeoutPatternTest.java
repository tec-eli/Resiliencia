package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.patterns.internal.Failures;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the Timeout pattern: virtual-thread execution, interruption on deadline,
 * outcome mapping, and event emission.
 */
class TimeoutPatternTest {

    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(50);
    private static final Duration GENEROUS_TIMEOUT = Duration.ofSeconds(5);

    @Test
    void should_returnValue_when_operationCompletesWithinTimeout() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));

        var result = timeout.call(() -> "done");

        assertThat(result).isEqualTo("done");
    }

    @Test
    void should_namePerCallWorkerThread_when_operationRunsOnDifferentInvocations() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));

        var firstName = timeout.call(() -> Thread.currentThread().getName());
        var secondName = timeout.call(() -> Thread.currentThread().getName());

        assertThat(firstName).startsWith("resiliencia-timeout-");
        assertThat(secondName).startsWith("resiliencia-timeout-");
        assertThat(firstName)
                .as("each call's worker thread must have a distinct, correlatable name")
                .isNotEqualTo(secondName);
    }

    @Test
    void should_throwResilienciaTimeoutException_when_operationExceedsTimeout() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT));

        var exception = assertThrows(ResilientTimeoutException.class, () ->
            timeout.call(TimeoutPatternTest::blockUntilInterrupted));
        assertThat(exception.timeout()).isEqualTo(SHORT_TIMEOUT);
        assertThat(exception.name()).isEqualTo("timeout-under-test");
        assertThat(exception).hasMessage("Timeout 'timeout-under-test' expired after " + SHORT_TIMEOUT);
    }

    @Test
    void should_interruptOperation_when_deadlinePasses() throws InterruptedException {
        var interrupted = new CountDownLatch(1);
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT));

        assertThrows(ResilientTimeoutException.class, () -> timeout.call(() -> {
            try {
                Thread.sleep(Duration.ofSeconds(30));
                return "never";
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }));

        assertThat(interrupted.await(5, TimeUnit.SECONDS))
                .as("worker thread should be interrupted when the deadline passes")
                .isTrue();
    }

    @Test
    void should_defaultCancelOnTimeoutToTrue_when_constructed() {
        assertThat(TimeoutConfig.of(GENEROUS_TIMEOUT).cancelOnTimeout()).isTrue();
    }

    @Test
    void should_notInterruptOperation_when_cancelOnTimeoutIsFalse() throws Exception {
        var interrupted = new CountDownLatch(1);
        var completedNaturally = new CountDownLatch(1);
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT).withCancelOnTimeout(false));

        assertThrows(ResilientTimeoutException.class, () -> timeout.call(() -> {
            try {
                Thread.sleep(Duration.ofMillis(200));
                completedNaturally.countDown();
                return "finished naturally";
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }));

        assertThat(completedNaturally.await(5, TimeUnit.SECONDS))
                .as("operation should be allowed to finish naturally when cancelOnTimeout is false")
                .isTrue();
        assertThat(interrupted.getCount())
                .as("worker thread should never have been interrupted")
                .isEqualTo(1);
    }

    @Test
    void should_returnFailureWithTheTimeout_when_usingOutcomeMethod() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT));

        var outcome = timeout.outcome(TimeoutPatternTest::blockUntilInterrupted);

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                        assertThat(failure.cause()).isInstanceOfSatisfying(ResilientTimeoutException.class,
                                expired -> assertThat(expired.timeout()).isEqualTo(SHORT_TIMEOUT)));
    }

    @Test
    void should_rethrowOriginalException_when_operationFailsBeforeDeadline() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        var boom = new IllegalStateException("boom");

        var exception = assertThrows(IllegalStateException.class, () ->
            timeout.call(() -> {
                throw boom;
            }));
        assertThat(exception).isSameAs(boom);
    }

    @Test
    void should_returnFailureOutcome_when_operationFailsBeforeDeadline() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        var boom = new IllegalStateException("boom");

        var outcome = timeout.outcome(() -> {
            throw boom;
        });

        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause()).isSameAs(boom));
    }

    @Test
    void should_emitSucceededEvent_when_operationCompletesWithinTimeout() {
        var events = new ArrayList<TimeoutEvent>();
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        timeout.events().subscribe(events::add);

        timeout.call(() -> "done");

        assertThat(events)
                .singleElement()
                .isInstanceOf(TimeoutEvent.Succeeded.class);
    }

    @Test
    void should_emitTimedOutEvent_when_deadlinePasses() {
        // Synchronized: the abandoned worker may append its own Abandoned* event concurrently,
        // asynchronously with respect to this thread, once it reacts to the interrupt.
        var events = Collections.synchronizedList(new ArrayList<TimeoutEvent>());
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT));
        timeout.events().subscribe(events::add);

        timeout.outcome(TimeoutPatternTest::blockUntilInterrupted);

        assertThat(events)
                .filteredOn(TimeoutEvent.TimedOut.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(TimeoutEvent.TimedOut.class, t ->
                        assertThat(t.timeout()).isEqualTo(SHORT_TIMEOUT));
    }

    @Test
    void should_emitAbandonedWorkerFailedEvent_when_interruptedWorkerEventuallyThrows() throws InterruptedException {
        var events = Collections.synchronizedList(new ArrayList<TimeoutEvent>());
        var workerDone = new CountDownLatch(1);
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT));
        timeout.events().subscribe(event -> {
            events.add((TimeoutEvent) event);
            if (event instanceof TimeoutEvent.AbandonedWorkerFailed) {
                workerDone.countDown();
            }
        });

        timeout.outcome(TimeoutPatternTest::blockUntilInterrupted);

        assertThat(workerDone.await(5, TimeUnit.SECONDS))
                .as("abandoned worker should eventually react to the interrupt and emit its event")
                .isTrue();
        assertThat(events)
                .filteredOn(TimeoutEvent.AbandonedWorkerFailed.class::isInstance)
                .singleElement()
                .isInstanceOfSatisfying(TimeoutEvent.AbandonedWorkerFailed.class, f ->
                        assertThat(f.failure()).isInstanceOf(IllegalStateException.class));
    }

    @Test
    void should_emitFailedEvent_when_operationFailsBeforeDeadline() {
        var events = new ArrayList<TimeoutEvent>();
        var boom = new IllegalStateException("boom");
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        timeout.events().subscribe(events::add);

        timeout.outcome(() -> {
            throw boom;
        });

        assertThat(events)
                .singleElement()
                .isInstanceOfSatisfying(TimeoutEvent.Failed.class, f ->
                        assertThat(f.failure()).isSameAs(boom));
    }

    @Test
    void should_emitFailedEvent_when_operationThrowsErrorBeforeDeadline() {
        var events = new ArrayList<TimeoutEvent>();
        var boom = new OutOfMemoryError("boom");
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        timeout.events().subscribe(events::add);

        assertThrows(OutOfMemoryError.class, () -> timeout.outcome(() -> {
            throw boom;
        }));

        assertThat(events)
                .singleElement()
                .isInstanceOfSatisfying(TimeoutEvent.Failed.class, f ->
                        assertThat(f.failure()).isSameAs(boom));
    }

    @Test
    void should_rethrowUnchanged_when_operationThrowsThrowableThatIsNotAnException() {
        var events = new ArrayList<TimeoutEvent>();
        var boom = new Throwable("boom");
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        timeout.events().subscribe(events::add);

        var thrown = assertThrows(Throwable.class, () -> timeout.call(() -> {
            throw Failures.<RuntimeException>rethrow(boom);
        }));

        assertThat(thrown).isSameAs(boom);
        assertThat(events)
                .singleElement()
                .isInstanceOfSatisfying(TimeoutEvent.Failed.class, f ->
                        assertThat(f.failure()).isSameAs(boom));
    }

    @Test
    void should_logError_when_abandonedWorkerThrowsOne() throws InterruptedException {
        var timeout = Timeout.of("payments", TimeoutConfig.of(SHORT_TIMEOUT));
        var reported = new CountDownLatch(1);
        timeout.events().subscribe(event -> {
            if (event instanceof TimeoutEvent.AbandonedWorkerFailed) {
                reported.countDown();
            }
        });
        var original = System.err;
        var log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));

        try {
            timeout.outcome(() -> {
                try {
                    return blockUntilInterrupted();
                } catch (Exception e) {
                    throw new OutOfMemoryError("late error");
                }
            });
            assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            System.setErr(original);
        }

        assertThat(log.toString(StandardCharsets.UTF_8)).contains("ERROR", "'payments'", "late error");
    }

    @Test
    void should_logErrorWithoutEvents_when_operationThrowsOneAfterItsCallerIsCancelled() throws InterruptedException {
        var timeout = Timeout.of("payments", TimeoutConfig.of(GENEROUS_TIMEOUT));
        var events = Collections.synchronizedList(new ArrayList<TimeoutEvent>());
        timeout.events().subscribe(events::add);
        var worker = new AtomicReference<Thread>();
        var operationStarted = new CountDownLatch(1);
        var releaseOperation = new CountDownLatch(1);
        var outcome = new AtomicReference<Outcome<String>>();
        var original = System.err;
        var log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));

        try {
            var caller = Thread.ofVirtual().start(() -> outcome.set(timeout.outcome(() -> {
                worker.set(Thread.currentThread());
                operationStarted.countDown();
                awaitUninterruptibly(releaseOperation);
                throw new OutOfMemoryError("late error");
            })));
            assertThat(operationStarted.await(5, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(caller.join(Duration.ofSeconds(5))).isTrue();
            releaseOperation.countDown();
            assertThat(worker.get().join(Duration.ofSeconds(5))).isTrue();
        } finally {
            System.setErr(original);
        }

        assertThat(outcome.get()).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(failure.cause()).isInstanceOf(CancelledException.class));
        assertThat(log.toString(StandardCharsets.UTF_8))
                .contains("ERROR", "'payments'", "after its caller was cancelled", "late error");
        assertThat(events).isEmpty();
    }

    @Test
    void should_emitAbandonedWorkerSucceededEvent_when_interruptedWorkerEventuallyReturns()
            throws InterruptedException {
        var events = Collections.synchronizedList(new ArrayList<TimeoutEvent>());
        var releaseWorker = new CountDownLatch(1);
        var workerDone = new CountDownLatch(1);
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(SHORT_TIMEOUT)
                .withCancelOnTimeout(false));
        timeout.events().subscribe(event -> {
            events.add((TimeoutEvent) event);
            if (event instanceof TimeoutEvent.AbandonedWorkerSucceeded) {
                workerDone.countDown();
            }
        });

        var outcome = timeout.outcome(() -> {
            awaitQuietly(releaseWorker);
            return "late result";
        });

        assertThat(outcome).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                assertThat(failure.cause()).isInstanceOf(ResilientTimeoutException.class));
        releaseWorker.countDown();

        assertThat(workerDone.await(5, TimeUnit.SECONDS))
                .as("the abandoned worker should eventually finish and report its success")
                .isTrue();
        assertThat(events)
                .filteredOn(TimeoutEvent.AbandonedWorkerSucceeded.class::isInstance)
                .hasSize(1);
        assertThat(events)
                .as("the caller already received the timeout; the worker's own Succeeded must never follow")
                .noneMatch(TimeoutEvent.Succeeded.class::isInstance);
    }

    @Test
    void should_returnFailureOutcome_when_callerThreadInterruptedWhileWaiting() throws InterruptedException {
        var operationStarted = new CountDownLatch(1);
        var releaseOperation = new CountDownLatch(1);
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        var outcomeRef = new AtomicReference<Outcome<String>>();
        var callerStarted = new CountDownLatch(1);

        var caller = Thread.ofVirtual().start(() -> {
            callerStarted.countDown();
            outcomeRef.set(timeout.outcome(() -> {
                operationStarted.countDown();
                awaitQuietly(releaseOperation);
                return "never observed by the caller";
            }));
        });

        assertThat(callerStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(operationStarted.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(20); // let the caller thread actually enter worker.join(timeout)
        caller.interrupt();
        caller.join(Duration.ofSeconds(5));

        assertThat(outcomeRef.get())
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause())
                                .isInstanceOf(CancelledException.class)
                                .hasMessageContaining("Interrupted"));

        releaseOperation.countDown();
    }

    @Test
    void should_returnOperationResult_when_listenerThrowsException() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));
        timeout.events().subscribe(event -> {
            throw new IllegalStateException("listener boom");
        });

        assertThat(timeout.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_throwNullPointerException_when_listenerIsNull() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));

        assertThatNullPointerException().isThrownBy(() -> timeout.events().subscribe(null));
    }

    @Test
    void should_reportTimeoutKind_when_patternKindQueried() {
        var timeout = Timeout.of("timeout-under-test", TimeoutConfig.of(GENEROUS_TIMEOUT));

        assertThat(timeout.patternKind()).isEqualTo(PatternKind.TIMEOUT);
        assertThat(timeout.patternName()).isEqualTo("timeout");
    }

    @Test
    void should_throwNullPointerException_when_timeoutIsNull() {
        assertThrows(NullPointerException.class, () ->
            Timeout.of("timeout-under-test", TimeoutConfig.of(null)));
    }

    @Test
    void should_throwNullPointerException_when_nameIsNull() {
        assertThrows(NullPointerException.class, () ->
            Timeout.of(null, TimeoutConfig.of(GENEROUS_TIMEOUT)));
    }

    @Test
    void should_throwIllegalArgumentException_when_timeoutIsNotPositive() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ZERO)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Timeout.of("timeout-under-test", TimeoutConfig.of(Duration.ofMillis(-1))));
    }

    @Test
    void should_leaveOriginalConfigurationUnchanged_when_timeoutIsReplaced() {
        var original = TimeoutConfig.of(SHORT_TIMEOUT);

        var reconfigured = original.withTimeout(GENEROUS_TIMEOUT);

        assertThat(original.timeout()).isEqualTo(SHORT_TIMEOUT);
        assertThat(reconfigured.timeout()).isEqualTo(GENEROUS_TIMEOUT);
    }

    @Test
    void should_leaveOriginalConfigurationUnchanged_when_cancelOnTimeoutIsReplaced() {
        var original = TimeoutConfig.of(SHORT_TIMEOUT);

        var reconfigured = original.withCancelOnTimeout(false);

        assertThat(original.cancelOnTimeout()).isTrue();
        assertThat(reconfigured.cancelOnTimeout()).isFalse();
    }

    /**
     * Blocks until interrupted by the timeout; converts the interrupt into an unchecked
     * exception as any interruption-aware operation would.
     */
    private static String blockUntilInterrupted() {
        try {
            Thread.sleep(Duration.ofSeconds(30));
            return "never";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException e) {
                // Keeps waiting: the operation under test ignores the interruption.
            }
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}

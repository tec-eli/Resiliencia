package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.ResilientException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the Bulkhead pattern: concurrency limiting, fail-fast and bounded-wait
 * rejection, permit release, outcome mapping, and event emission.
 */
class BulkheadPatternTest {

    @Test
    void should_shareOnePermitLimit_when_usedAcrossResultTypes() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));

        String result = bulkhead.call(() -> {
            Outcome<Integer> nested = bulkhead.outcome(() -> 1);
            assertThat(nested).isInstanceOfSatisfying(Outcome.Failure.class, failure ->
                    assertThat(failure.cause()).isInstanceOf(BulkheadFullException.class));
            return "held";
        });

        assertThat(result).isEqualTo("held");
    }

    @Test
    void should_returnValue_when_underConcurrencyLimit() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(2));

        var result = bulkhead.call(() -> "done");

        assertThat(result).isEqualTo("done");
    }

    @Test
    void should_throwBulkheadFullException_when_allPermitsInUse() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));

        withPermitHeld(bulkhead, () -> {
            var exception = assertThrows(BulkheadFullException.class, () ->
                bulkhead.call(() -> "rejected"));
            assertThat(exception.maxConcurrentCalls()).isEqualTo(1);
            assertThat(exception.maxWait()).isEqualTo(Duration.ZERO);
        });
    }

    @Test
    void should_returnFailureWithBulkheadFullException_when_usingOutcomeMethod() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));

        withPermitHeld(bulkhead, () -> {
            var outcome = bulkhead.outcome(() -> "rejected");

            assertThat(outcome)
                    .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                            assertThat(f.cause()).isInstanceOf(BulkheadFullException.class));
        });
    }

    @Test
    void should_waitForPermit_when_maxWaitConfigured() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(Duration.ofSeconds(5)));
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);

        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();

        var waiterResult = new AtomicReference<String>();
        var waiter = Thread.ofVirtual().start(() ->
                waiterResult.set(bulkhead.call(() -> "waited")));

        // Free the permit once the waiter is actually queuing for it.
        awaitBlockedOnPermit(waiter);
        releaseHolder.countDown();

        holder.join(Duration.ofSeconds(5));
        waiter.join(Duration.ofSeconds(5));
        assertThat(waiterResult.get()).isEqualTo("waited");
    }

    @Test
    void should_waitFullMaxWait_when_maxWaitIsBelowOneMillisecond() throws Exception {
        var maxWait = Duration.ofNanos(500_000);
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(maxWait));
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);

        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();

        var start = System.nanoTime();
        assertThrows(BulkheadFullException.class, () -> bulkhead.call(() -> "rejected"));
        var elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(elapsed).isGreaterThanOrEqualTo(maxWait);

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));
    }

    @Test
    void should_rejectCall_when_maxWaitExpiresWithoutPermitBecomingAvailable() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(Duration.ofMillis(100)));
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);

        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();

        var exception = assertThrows(BulkheadFullException.class, () ->
                bulkhead.call(() -> "should_timeout_waiting"));

        assertThat(exception.maxConcurrentCalls()).isEqualTo(1);
        assertThat(exception.maxWait()).isEqualTo(Duration.ofMillis(100));

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));
    }

    @Test
    void should_returnFailureWithInterruptFlag_when_threadInterruptedWhileWaitingForPermit()
            throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(Duration.ofSeconds(10)));
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);

        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();

        var outcomeRef = new AtomicReference<Outcome<String>>();
        var waiterStarted = new CountDownLatch(1);
        var waiter = Thread.ofVirtual().start(() -> {
            waiterStarted.countDown();
            outcomeRef.set(bulkhead.outcome(() -> "should_be_interrupted"));
        });

        assertThat(waiterStarted.await(5, TimeUnit.SECONDS)).isTrue();
        awaitBlockedOnPermit(waiter);
        waiter.interrupt();

        waiter.join(Duration.ofSeconds(5));

        // The outcome should be a Failure with a ResilientException about interruption
        var outcome = outcomeRef.get();
        assertThat(outcome)
                .isInstanceOfSatisfying(Outcome.Failure.class, f ->
                        assertThat(f.cause())
                                .isInstanceOf(ResilientException.class)
                                .hasMessageContaining("Interrupted"));

        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));
    }

    @Test
    void should_releasePermit_when_operationFails() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));

        assertThrows(IllegalStateException.class, () -> bulkhead.call(() -> {
            throw new IllegalStateException("boom");
        }));

        assertThat(bulkhead.call(() -> "recovered")).isEqualTo("recovered");
    }

    @Test
    void should_releasePermitOnError_when_operationThrowsError() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));
        var events = new ArrayList<BulkheadEvent>();
        bulkhead.events().subscribe(events::add);

        // First call throws an Error subclass
        var error = new LinkageError("boom");
        var caughtError = assertThrows(LinkageError.class, () ->
                bulkhead.call(() -> {
                    throw error;
                }));
        assertThat(caughtError).isSameAs(error);

        // The permit must have been released, so a second call should succeed
        assertThat(bulkhead.call(() -> "recovered")).isEqualTo("recovered");

        // Verify that a Finished event was emitted after the Error, confirming permit release
        var finishedEvents = events.stream()
                .filter(BulkheadEvent.Finished.class::isInstance)
                .toList();
        assertThat(finishedEvents).hasSize(2);
    }

    @Test
    void should_rethrowOriginalException_when_operationFails() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));
        var boom = new IllegalStateException("boom");

        var exception = assertThrows(IllegalStateException.class, () ->
            bulkhead.call(() -> {
                throw boom;
            }));
        assertThat(exception).isSameAs(boom);
    }

    @Test
    void should_neverExceedConcurrencyLimit_when_calledFromManyThreads() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(2).withMaxWait(Duration.ofSeconds(10)));
        var inFlight = new AtomicInteger(0);
        var maxObserved = new AtomicInteger(0);
        // Rendezvous the first two permit holders so the overlap is guaranteed rather than
        // merely likely: both must arrive before either proceeds, forcing maxObserved to 2.
        // Later callers count down an already-zero latch and pass straight through.
        var firstTwoOverlap = new CountDownLatch(2);

        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 10; i++) {
            threads.add(Thread.ofVirtual().start(() -> bulkhead.call(() -> {
                var current = inFlight.incrementAndGet();
                maxObserved.accumulateAndGet(current, Math::max);
                firstTwoOverlap.countDown();
                awaitQuietly(firstTwoOverlap);
                inFlight.decrementAndGet();
                return "done";
            })));
        }
        for (var thread : threads) {
            thread.join(Duration.ofSeconds(10));
        }

        // The rendezvous above guarantees the first two callers overlap; the semaphore must
        // still ensure a third never joins them.
        assertThat(maxObserved.get()).isEqualTo(2);
    }

    @Test
    void should_emitPermittedAndFinishedEvents_when_callSucceeds() {
        var events = new ArrayList<BulkheadEvent>();
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));
        bulkhead.events().subscribe(events::add);

        bulkhead.call(() -> "done");

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOfSatisfying(BulkheadEvent.Permitted.class,
                p -> assertThat(p.activeCalls()).isEqualTo(1));
        assertThat(events.get(1)).isInstanceOfSatisfying(BulkheadEvent.Finished.class,
                f -> assertThat(f.activeCalls()).isZero());
    }

    @Test
    void should_reportActiveCallCount_when_secondCallOverlapsFirst() throws Exception {
        var events = new ArrayList<BulkheadEvent>();
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(2));
        bulkhead.events().subscribe(events::add);
        var firstInside = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);

        var first = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            firstInside.countDown();
            awaitQuietly(releaseFirst);
            return "first";
        }));
        assertThat(firstInside.await(5, TimeUnit.SECONDS)).isTrue();

        bulkhead.call(() -> "second");

        releaseFirst.countDown();
        first.join(Duration.ofSeconds(5));

        var permitted = events.stream()
                .filter(BulkheadEvent.Permitted.class::isInstance)
                .map(BulkheadEvent.Permitted.class::cast)
                .toList();
        assertThat(permitted).hasSize(2);
        assertThat(permitted.get(0).activeCalls()).isEqualTo(1);
        assertThat(permitted.get(1).activeCalls()).isEqualTo(2);
    }

    @Test
    void should_emitRejectedEvent_when_bulkheadIsFull() throws Exception {
        var events = new ArrayList<BulkheadEvent>();
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));
        bulkhead.events().subscribe(events::add);

        withPermitHeld(bulkhead, () -> {
            bulkhead.outcome(() -> "rejected");

            // The permit holder emits its own Permitted event; the rejected call must add a Rejected one.
            assertThat(events).hasAtLeastOneElementOfType(BulkheadEvent.Rejected.class);
        });
    }

    @Test
    void should_returnOperationResult_when_listenerThrowsException() {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1));
        bulkhead.events().subscribe(event -> {
            throw new IllegalStateException("listener boom");
        });

        assertThat(bulkhead.call(() -> "done")).isEqualTo("done");
    }

    @Test
    void should_notOverflow_when_maxWaitExceedsMaxMillisDuration() throws Exception {
        // Duration.toMillis() would throw ArithmeticException for a duration this large
        // Bulkhead must clamp it to Long.MAX_VALUE instead of letting that escape.
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(1)
                .withMaxWait(Duration.ofMillis(Long.MAX_VALUE).plusDays(1)));
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);

        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();

        var waiterResult = new AtomicReference<String>();
        var waiter = Thread.ofVirtual().start(() -> waiterResult.set(bulkhead.call(() -> "waited")));

        awaitBlockedOnPermit(waiter);
        releaseHolder.countDown();
        holder.join(Duration.ofSeconds(5));
        waiter.join(Duration.ofSeconds(5));

        assertThat(waiterResult.get()).isEqualTo("waited");
    }

    @Test
    void should_throwNullPointerException_when_listenerIsNull() {
        assertThatNullPointerException()
            .isThrownBy(() -> Bulkhead.of("bulkhead", BulkheadConfig.of(1)).events().subscribe(null));
    }

    @Test
    void should_reportBulkheadKind_when_patternKindQueried() {
        assertThat(Bulkhead.of("bulkhead", BulkheadConfig.of(1)).patternKind()).isEqualTo(PatternKind.BULKHEAD);
        assertThat(Bulkhead.of("bulkhead", BulkheadConfig.of(1)).patternName()).isEqualTo("bulkhead");
    }

    @Test
    void should_throwIllegalArgumentException_when_configurationInvalid() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> Bulkhead.of("bulkhead", BulkheadConfig.of(0)));

        var config = BulkheadConfig.of(1);

        assertThatIllegalArgumentException()
            .isThrownBy(() -> config.withMaxWait(Duration.ofMillis(-1)));
        assertThatNullPointerException()
            .isThrownBy(() -> config.withMaxWait(null));
    }

    @Test
    void should_keepPermitsSeparate_when_twoInstancesShareConfiguration() throws Exception {
        var original = Bulkhead.of("bulkhead", BulkheadConfig.of(1));

        var other = Bulkhead.of("bulkhead", original.config());

        withPermitHeld(original, () ->
                assertThat(other.call(() -> "independent")).isEqualTo("independent"));
    }

    @Test
    void should_reportCallsHoldingAPermit_when_activeCallsQueried() throws Exception {
        var bulkhead = Bulkhead.of("bulkhead", BulkheadConfig.of(2));

        withPermitHeld(bulkhead, () -> assertThat(bulkhead.activeCalls()).isEqualTo(1));

        assertThat(bulkhead.activeCalls()).isZero();
    }

    /**
     * Runs the assertion while another virtual thread holds one of the bulkhead's permits,
     * then releases the holder and waits for it to finish.
     */
    private static void withPermitHeld(Bulkhead bulkhead, Runnable assertion) throws InterruptedException {
        var holderInside = new CountDownLatch(1);
        var releaseHolder = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            holderInside.countDown();
            awaitQuietly(releaseHolder);
            return "holder";
        }));
        assertThat(holderInside.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            assertion.run();
        } finally {
            releaseHolder.countDown();
            holder.join(Duration.ofSeconds(5));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResilientException("interrupted", e);
        }
    }

    /**
     * Polls until {@code thread} is blocked waiting for a permit (a bulkhead wait parks on
     * {@link java.util.concurrent.Semaphore#tryAcquire(long, TimeUnit)}, so a queued thread sits
     * in {@code TIMED_WAITING}), instead of a fixed-duration {@code Thread.sleep} that would be
     * racy under load and is flagged by Sonar (java:S2925).
     */
    private static void awaitBlockedOnPermit(Thread thread) {
        var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(thread.getName() + " never reached TIMED_WAITING waiting for a permit");
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void should_releasePermit_when_listenerThrowsErrorOnPermitted() {
        var firstEvent = new AtomicBoolean(true);
        var bulkhead = Bulkhead.of("test", BulkheadConfig.of(1));
        bulkhead.events().subscribe(event -> {
            if (event instanceof BulkheadEvent.Permitted && firstEvent.getAndSet(false)) {
                throw new AssertionError("listener failure");
            }
        });

        assertThatThrownBy(() -> bulkhead.call(() -> "first")).isInstanceOf(AssertionError.class);
        var result = bulkhead.call(() -> "second");

        assertThat(result).isEqualTo("second");
    }
}

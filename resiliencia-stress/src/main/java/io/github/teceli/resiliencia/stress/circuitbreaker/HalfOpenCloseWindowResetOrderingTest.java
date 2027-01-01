package io.github.teceli.resiliencia.stress.circuitbreaker;

import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerEvent;
import io.github.teceli.resiliencia.stress.support.ManualClock;
import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Expect;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.III_Result;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@JCStressTest
@State
@Outcome(id = "1, 2, 1", expect = Expect.ACCEPTABLE, desc = "Closed, then reopened by the failing call.")
@Outcome(id = "0, 2, 1", expect = Expect.ACCEPTABLE, desc = "The failing test call reopened the circuit.")
@Outcome(id = "1, 1, 0", expect = Expect.ACCEPTABLE, desc = "The failing call was rejected and the circuit closed.")
@Outcome(expect = Expect.FORBIDDEN, desc = "The failing call ran and was lost, or an unexpected transition.")
public class HalfOpenCloseWindowResetOrderingTest {

    private static final Duration WAIT_DURATION = Duration.ofSeconds(30);
    private static final int PERMITTED_CALLS_IN_HALF_OPEN_STATE = 3;

    private final AtomicInteger closedCount = new AtomicInteger(0);
    private final AtomicInteger openedCount = new AtomicInteger(0);
    private final AtomicInteger failingCallRuns = new AtomicInteger(0);
    private final ManualClock clock = ManualClock.create();

    private final CircuitBreaker breaker =
            CircuitBreaker.of("stress-close-window-reset-ordering", CircuitBreakerConfig.defaults()
        .withSlidingWindowSize(1)
        .withFailureRateThreshold(0.5)
        .withWaitDurationInOpenState(WAIT_DURATION)
        .withPermittedCallsInHalfOpenState(PERMITTED_CALLS_IN_HALF_OPEN_STATE)
        .withClock(clock));

    public HalfOpenCloseWindowResetOrderingTest() {
        breaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Closed) {
                closedCount.incrementAndGet();
            } else if (event instanceof CircuitBreakerEvent.Opened) {
                openedCount.incrementAndGet();
            }
        });
        breaker.outcome(() -> {
            throw new IllegalStateException("stress-induced failure");
        });
        clock.advance(WAIT_DURATION);
        breaker.outcome(() -> "ok");
    }

    @Actor
    public void actor1() {
        breaker.outcome(() -> "ok");
    }

    @Actor
    public void actor2() {
        breaker.outcome(() -> "ok");
    }

    @Actor
    public void actor3() {
        breaker.outcome(() -> {
            failingCallRuns.incrementAndGet();
            throw new IllegalStateException("stress-induced failure");
        });
    }

    @Arbiter
    public void arbiter(III_Result r) {
        r.r1 = closedCount.get();
        r.r2 = openedCount.get();
        r.r3 = failingCallRuns.get();
    }
}

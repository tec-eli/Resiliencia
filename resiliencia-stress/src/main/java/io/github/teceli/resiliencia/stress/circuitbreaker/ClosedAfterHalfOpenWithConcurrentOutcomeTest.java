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
import org.openjdk.jcstress.infra.results.II_Result;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@JCStressTest
@State
@Outcome(id = "1, 7", expect = Expect.ACCEPTABLE, desc = "Circuit closed exactly once, every call recorded.")
@Outcome(expect = Expect.FORBIDDEN, desc = "Circuit closed zero or more than once, or unexpected outcome count.")
public class ClosedAfterHalfOpenWithConcurrentOutcomeTest {

    private static final Duration WAIT_DURATION = Duration.ofSeconds(30);
    private static final int PERMITTED_CALLS_IN_HALF_OPEN_STATE = 4;

    private final AtomicInteger closedCount = new AtomicInteger(0);
    private final AtomicInteger recordedCount = new AtomicInteger(0);
    private final ManualClock clock = ManualClock.create();

    private final CircuitBreaker breaker =
            CircuitBreaker.of("stress-concurrent-outcome-during-close", CircuitBreakerConfig.defaults()
        .withSlidingWindowSize(3)
        .withFailureRateThreshold(0.5)
        .withWaitDurationInOpenState(WAIT_DURATION)
        .withPermittedCallsInHalfOpenState(PERMITTED_CALLS_IN_HALF_OPEN_STATE)
        .withClock(clock));

    public ClosedAfterHalfOpenWithConcurrentOutcomeTest() {
        breaker.events().subscribe(event -> {
            if (event instanceof CircuitBreakerEvent.Closed) {
                closedCount.incrementAndGet();
            } else if (event instanceof CircuitBreakerEvent.CallRecorded) {
                recordedCount.incrementAndGet();
            }
        });
        for (int i = 0; i < 3; i++) {
            breaker.outcome(() -> {
                throw new IllegalStateException("stress-induced failure");
            });
        }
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
        breaker.outcome(() -> "ok");
    }

    @Arbiter
    public void arbiter(II_Result r) {
        r.r1 = closedCount.get();
        r.r2 = recordedCount.get();
    }
}

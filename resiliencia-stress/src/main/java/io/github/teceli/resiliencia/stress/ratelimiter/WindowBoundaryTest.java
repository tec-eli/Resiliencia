package io.github.teceli.resiliencia.stress.ratelimiter;

import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterConfig;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimitExceededException;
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
@Outcome(id = "4, 0", expect = Expect.ACCEPTABLE,
        desc = "Two calls admitted in each window.")
@Outcome(id = "3, 1", expect = Expect.ACCEPTABLE,
        desc = "One window got a single attempt.")
@Outcome(id = "2, 2", expect = Expect.ACCEPTABLE,
        desc = "The crossing happened before any other actor attempted.")
@Outcome(expect = Expect.FORBIDDEN,
        desc = "A permit was lost or double-counted.")
public class WindowBoundaryTest {

    private static final int LIMIT = 2;
    private static final Duration PERIOD = Duration.ofSeconds(10);

    private final AtomicInteger admittedCount = new AtomicInteger(0);
    private final AtomicInteger rejectedCount = new AtomicInteger(0);
    private final ManualClock clock = ManualClock.create();

    private final RateLimiter limiter = RateLimiter.of("stress-window-boundary", RateLimiterConfig.of(LIMIT, PERIOD)
            .withClock(clock)
            .withMaxWait(Duration.ZERO)); // No waiting, fail fast to simplify assertions

    private void attemptAcquire() {
        try {
            limiter.call(() -> "ok");
            admittedCount.incrementAndGet();
        } catch (RateLimitExceededException rejected) {
            rejectedCount.incrementAndGet();
        }
    }

    @Actor
    public void actor1() {
        attemptAcquire();
    }

    @Actor
    public void actor2() {
        attemptAcquire();
    }

    @Actor
    public void actor3() {
        attemptAcquire();
    }

    @Actor
    public void actor4() {
        clock.advance(PERIOD);
        attemptAcquire();
    }

    @Arbiter
    public void arbiter(II_Result r) {
        r.r1 = admittedCount.get();
        r.r2 = rejectedCount.get();
    }
}

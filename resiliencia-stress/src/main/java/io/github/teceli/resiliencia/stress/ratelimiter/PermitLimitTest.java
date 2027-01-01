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
@Outcome(id = "3, 1", expect = Expect.ACCEPTABLE, desc = "Exactly 3 calls admitted, the fourth rejected.")
@Outcome(expect = Expect.FORBIDDEN, desc = "Either a wrong number of admits or some unexplained outcome.")
public class PermitLimitTest {

    private static final int LIMIT = 3;
    private static final Duration PERIOD = Duration.ofSeconds(60);

    private final AtomicInteger admittedCount = new AtomicInteger(0);
    private final AtomicInteger rejectedCount = new AtomicInteger(0);
    private final ManualClock clock = ManualClock.create();

    private final RateLimiter limiter = RateLimiter.of("stress-permit-limit", RateLimiterConfig.of(LIMIT, PERIOD)
            .withClock(clock));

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
        attemptAcquire();
    }

    @Arbiter
    public void arbiter(II_Result r) {
        r.r1 = admittedCount.get();
        r.r2 = rejectedCount.get();
    }
}

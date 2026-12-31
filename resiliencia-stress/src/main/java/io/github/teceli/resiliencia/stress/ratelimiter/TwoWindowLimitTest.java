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
import org.openjdk.jcstress.infra.results.I_Result;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@JCStressTest
@State
@Outcome(id = "4", expect = Expect.ACCEPTABLE,
        desc = "Both windows full (2 each).")
@Outcome(id = "3", expect = Expect.ACCEPTABLE,
        desc = "One window got a single attempt.")
@Outcome(id = "2", expect = Expect.ACCEPTABLE,
        desc = "The crossing happened before any other actor attempted.")
@Outcome(expect = Expect.FORBIDDEN,
        desc = "More than 4 permits, or a permit lost.")
public class TwoWindowLimitTest {

    private static final int LIMIT = 2;
    private static final Duration PERIOD = Duration.ofSeconds(10);

    private final AtomicInteger totalAdmittedCount = new AtomicInteger(0);
    private final ManualClock clock = ManualClock.create();

    private final RateLimiter limiter = RateLimiter.of("stress-two-window-limit", RateLimiterConfig.of(LIMIT, PERIOD)
            .withClock(clock)
            .withMaxWait(Duration.ZERO));

    public TwoWindowLimitTest() {
        clock.advance(Duration.ofSeconds(9));
    }

    private void attemptAcquire() {
        try {
            limiter.call(() -> "ok");
            totalAdmittedCount.incrementAndGet();
        } catch (RateLimitExceededException rejected) {
            // Expected: no waiting, so rejected calls just increment rejection counter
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
    public void arbiter(I_Result r) {
        r.r1 = totalAdmittedCount.get();
    }
}

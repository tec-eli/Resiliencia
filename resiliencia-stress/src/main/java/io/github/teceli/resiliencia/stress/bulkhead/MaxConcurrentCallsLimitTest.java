package io.github.teceli.resiliencia.stress.bulkhead;

import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Expect;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.I_Result;

import java.util.concurrent.atomic.AtomicInteger;

@JCStressTest
@State
@Outcome(id = "1", expect = Expect.ACCEPTABLE, desc = "The calls never overlapped.")
@Outcome(id = "2", expect = Expect.ACCEPTABLE, desc = "Max concurrent calls respected: at most 2.")
@Outcome(expect = Expect.FORBIDDEN, desc = "Concurrency limit violated: more than 2 concurrent calls.")
public class MaxConcurrentCallsLimitTest {

    private static final int MAX_CONCURRENT = 2;

    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger maxObserved = new AtomicInteger(0);

    private final Bulkhead bulkhead = Bulkhead.of("stress-max-concurrent-limit", BulkheadConfig.of(MAX_CONCURRENT));

    private void attemptCall() {
        bulkhead.outcome(() -> {
            int current = inFlight.incrementAndGet();
            maxObserved.accumulateAndGet(current, Math::max);
            // Spin briefly to allow other actors to observe concurrent execution
            spinBriefly();
            inFlight.decrementAndGet();
            return "done";
        });
    }

    private static void spinBriefly() {
        for (int i = 0; i < 1000; i++) {
            Thread.onSpinWait();
        }
    }

    @Actor
    public void actor1() {
        attemptCall();
    }

    @Actor
    public void actor2() {
        attemptCall();
    }

    @Actor
    public void actor3() {
        attemptCall();
    }

    @Actor
    public void actor4() {
        attemptCall();
    }

    @Arbiter
    public void arbiter(I_Result r) {
        r.r1 = maxObserved.get();
    }
}

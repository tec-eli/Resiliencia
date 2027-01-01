package io.github.teceli.resiliencia.stress.bulkhead;

import io.github.teceli.resiliencia.core.api.Outcome.Failure;
import io.github.teceli.resiliencia.core.api.Outcome.Success;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.spi.ComposedOperation;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadEvent;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Expect;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.LII_Result;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

@JCStressTest
@State
@Outcome(id = "success, 1, 0", expect = Expect.ACCEPTABLE, desc = "It got the permit in time.")
@Outcome(id = "timeout, 1, 0", expect = Expect.ACCEPTABLE, desc = "It got the permit and the timeout expired later.")
@Outcome(id = "rejected, 0, 0", expect = Expect.ACCEPTABLE, desc = "The timeout expired first, so it never ran.")
@Outcome(id = "timeout, 0, 0", expect = Expect.ACCEPTABLE, desc = "The timeout expired before the wait began.")
@Outcome(expect = Expect.FORBIDDEN, desc = "A rejected call ran, or a permit was lost.")
public class TimeoutWhileWaitingForPermitTest {

    private static final int MAX_HOLD_NANOS = 100_000;

    private final AtomicInteger readyActors = new AtomicInteger();
    private final AtomicInteger runs = new AtomicInteger();
    private final AtomicInteger finishedCalls = new AtomicInteger();

    private final Bulkhead bulkhead = Bulkhead.of("stress-permit-wait",
            BulkheadConfig.of(1).withMaxWait(Duration.ofMinutes(1)));
    private final Timeout timeout = Timeout.of("stress-permit-wait",
            TimeoutConfig.of(Duration.ofNanos(20_000)).withCancelOnTimeout(false));

    private String result;

    public TimeoutWhileWaitingForPermitTest() {
        bulkhead.events().subscribe(event -> {
            if (event instanceof BulkheadEvent.Rejected || event instanceof BulkheadEvent.Finished) {
                finishedCalls.incrementAndGet();
            }
        });
    }

    private void awaitOtherActor() {
        readyActors.incrementAndGet();
        while (readyActors.get() < 2) {
            Thread.onSpinWait();
        }
    }

    private final class BulkheadCall implements ComposedOperation<Integer, RuntimeException> {
        @Override
        public Integer execute() {
            return bulkhead.call(runs::incrementAndGet);
        }

        @Override
        public boolean goesThrough(PatternKind kind) {
            return kind == PatternKind.BULKHEAD;
        }
    }

    @Actor
    public void timedCall() {
        awaitOtherActor();
        result = switch (timeout.outcome(new BulkheadCall())) {
            case Success<Integer> success -> "success";
            case Failure<Integer>(BulkheadFullException rejection) -> "rejected";
            case Failure<Integer> failure -> "timeout";
        };
    }

    @Actor
    public void permitHolder() {
        awaitOtherActor();
        bulkhead.call(() -> {
            var start = System.nanoTime();
            var hold = ThreadLocalRandom.current().nextInt(MAX_HOLD_NANOS);
            while (System.nanoTime() - start < hold) {
                Thread.onSpinWait();
            }
            return "done";
        });
    }

    @Arbiter
    public void arbiter(LII_Result r) {
        while (finishedCalls.get() < 2) {
            Thread.onSpinWait();
        }
        r.r1 = result;
        r.r2 = runs.get();
        r.r3 = bulkhead.activeCalls();
    }
}

package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A pass-through {@link Resilient} for testing code that composes or accepts patterns
 * (e.g. Policy chains) without pulling in real pattern behavior. Executes the operation
 * directly, counts invocations, and can impersonate any {@link PatternKind} / pattern name.
 *
 * <p>Configured via {@code withX} copy methods; each returns a new
 * instance with a fresh call count.
 */
public final class FakeResilient extends Resilient {

    private final String patternName;
    private final PatternKind patternKind;
    private final Runnable onCall;
    private final AtomicInteger callCount = new AtomicInteger();

    private FakeResilient(String patternName, PatternKind patternKind, Runnable onCall) {
        this.patternName = Objects.requireNonNull(patternName, "patternName must not be null");
        this.patternKind = Objects.requireNonNull(patternKind, "patternKind must not be null");
        this.onCall = Objects.requireNonNull(onCall, "onCall must not be null");
    }

    /**
     * A fake that simply executes the operation, reporting itself as a CUSTOM pattern.
     */
    public static FakeResilient passthrough() {
        return new FakeResilient("fake", PatternKind.CUSTOM, () -> { });
    }

    /**
     * Report the given name as {@link #patternName()}.
     */
    public FakeResilient withPatternName(String patternName) {
        return new FakeResilient(patternName, patternKind, onCall);
    }

    /**
     * Report the given kind as {@link #patternKind()}, for example to test the order validation of a Policy.
     */
    public FakeResilient withPatternKind(PatternKind patternKind) {
        return new FakeResilient(patternName, patternKind, onCall);
    }

    /**
     * Run the given hook each time this fake executes, before the operation — useful for
     * recording execution order across a chain of fakes.
     */
    public FakeResilient withOnCall(Runnable onCall) {
        return new FakeResilient(patternName, patternKind, onCall);
    }

    /**
     * How many times this instance has run an operation.
     */
    public int callCount() {
        return callCount.get();
    }

    @Override
    public String patternName() {
        return patternName;
    }

    @Override
    public PatternKind patternKind() {
        return patternKind;
    }

    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        callCount.incrementAndGet();
        onCall.run();
        return operation.execute();
    }
}

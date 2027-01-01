package io.github.teceli.resiliencia.patterns.circuitbreaker;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The options of a CircuitBreaker. Immutable: each {@code withX} method returns a new configuration
 * and leaves this one unchanged, so one configuration can be shared and refined freely.
 */
public final class CircuitBreakerConfig {

    private static final CircuitBreakerConfig DEFAULTS = new CircuitBreakerConfig(new Values());

    private final Values values;

    private CircuitBreakerConfig(Values values) {
        this.values = values;
    }

    /**
     * Opens when half of the last 10 calls failed, waits 60 seconds and then tries 3 test calls. No
     * call counts as slow, and every {@code Exception} counts as a failure.
     */
    public static CircuitBreakerConfig defaults() {
        return DEFAULTS;
    }

    private CircuitBreakerConfig with(Consumer<Values> change) {
        var changed = new Values(values);
        change.accept(changed);
        return new CircuitBreakerConfig(changed);
    }

    /**
     * Fraction of the calls in the sliding window that must fail to open the circuit. Must be
     * greater than 0.0 and at most 1.0. Default: 0.5.
     */
    public CircuitBreakerConfig withFailureRateThreshold(double failureRateThreshold) {
        requireRate(failureRateThreshold, "failureRateThreshold");
        return with(changed -> changed.failureRateThreshold = failureRateThreshold);
    }

    /**
     * Fraction of the calls in the sliding window that must be slow, as set with
     * {@link #withSlowCallDurationThreshold}, to open the circuit. Must be greater than 0.0 and at
     * most 1.0. Default: 1.0, so slow calls only open the circuit when every call is slow. The test
     * calls of a HalfOpen circuit are compared with it too, to decide whether the circuit can close.
     */
    public CircuitBreakerConfig withSlowCallRateThreshold(double slowCallRateThreshold) {
        requireRate(slowCallRateThreshold, "slowCallRateThreshold");
        return with(changed -> changed.slowCallRateThreshold = slowCallRateThreshold);
    }

    /**
     * A call that takes longer than this is slow. Must not be negative. Default: no limit, so no
     * call is slow.
     */
    public CircuitBreakerConfig withSlowCallDurationThreshold(Duration slowCallDurationThreshold) {
        requireNonNegative(slowCallDurationThreshold, "slowCallDurationThreshold");
        return with(changed -> changed.slowCallDurationThreshold = slowCallDurationThreshold);
    }

    /**
     * How many of the most recent calls are used to calculate the rates. The circuit never opens
     * before this many calls were recorded. Must be at least 1. Default: 10.
     */
    public CircuitBreakerConfig withSlidingWindowSize(int slidingWindowSize) {
        requireAtLeastOne(slidingWindowSize, "slidingWindowSize");
        return with(changed -> changed.slidingWindowSize = slidingWindowSize);
    }

    /**
     * How long the circuit stays Open before test calls are let through. Must not be negative.
     * Default: 60 seconds.
     */
    public CircuitBreakerConfig withWaitDurationInOpenState(Duration waitDurationInOpenState) {
        requireNonNegative(waitDurationInOpenState, "waitDurationInOpenState");
        return with(changed -> changed.waitDurationInOpenState = waitDurationInOpenState);
    }

    /**
     * How many test calls are let through while HalfOpen. The circuit closes when all of them
     * succeed, and opens again when any of them fails. Must be at least 1. Default: 3.
     */
    public CircuitBreakerConfig withPermittedCallsInHalfOpenState(int permittedCallsInHalfOpenState) {
        requireAtLeastOne(permittedCallsInHalfOpenState, "permittedCallsInHalfOpenState");
        return with(changed -> changed.permittedCallsInHalfOpenState = permittedCallsInHalfOpenState);
    }

    /**
     * How long to wait for the test calls to finish, counted from the moment the last one was let
     * through. After that, the next call opens the circuit again. Must be greater than zero.
     * Default: 60 seconds.
     */
    public CircuitBreakerConfig withMaxWaitDurationInHalfOpenState(Duration maxWaitDurationInHalfOpenState) {
        Objects.requireNonNull(maxWaitDurationInHalfOpenState, "maxWaitDurationInHalfOpenState must not be null");
        if (maxWaitDurationInHalfOpenState.isNegative() || maxWaitDurationInHalfOpenState.isZero()) {
            throw new IllegalArgumentException("maxWaitDurationInHalfOpenState must be > 0");
        }
        return with(changed -> changed.maxWaitDurationInHalfOpenState = maxWaitDurationInHalfOpenState);
    }

    /**
     * Exception types that count as failures. Any other exception of the operation is recorded as a
     * successful call. An expired timeout or an open circuit inside this one always counts as a failure,
     * unless {@link #withIgnoreOn} lists its exception. Any other rejected call is never recorded, even if
     * this list covers it, because the operation never ran. An {@code Error} always counts as a failure.
     * Default: an empty list, which means every {@code Exception}.
     */
    public CircuitBreakerConfig withRecordOn(List<Class<? extends Exception>> recordOn) {
        var copy = List.copyOf(Objects.requireNonNull(recordOn, "recordOn must not be null"));
        return with(changed -> changed.recordOn = copy);
    }

    /**
     * Exception types that are not recorded at all, neither as a failure nor as a success. They take
     * precedence over {@link #withRecordOn}. An {@code Error} can't be ignored: it always counts as a
     * failure. Default: none.
     */
    public CircuitBreakerConfig withIgnoreOn(List<Class<? extends Exception>> ignoreOn) {
        var copy = List.copyOf(Objects.requireNonNull(ignoreOn, "ignoreOn must not be null"));
        return with(changed -> changed.ignoreOn = copy);
    }

    /**
     * Records a call that returned a value as a failure if the predicate says so, for example an HTTP
     * response with an error status. Only values of {@code resultType} are tested; any other value,
     * or {@code null}, counts as successful. A primitive type such as {@code int.class} is the same as
     * its wrapper. If the predicate throws an {@code Exception}, that is
     * logged and the call counts as successful. A later call replaces the predicate. Default: none.
     */
    public <R> CircuitBreakerConfig withRecordOnResult(Class<R> resultType, Predicate<? super R> recordOnResult) {
        Objects.requireNonNull(resultType, "resultType must not be null");
        Objects.requireNonNull(recordOnResult, "recordOnResult must not be null");
        var boxedType = boxed(resultType);
        Predicate<Object> typedPredicate = result ->
                boxedType.isInstance(result) && recordOnResult.test(boxedType.cast(result));
        return with(changed -> changed.recordOnResult = typedPredicate);
    }

    /** A result is always an object, so no result is ever an instance of a primitive type. */
    @SuppressWarnings("unchecked") // int.class and Integer.class are both a Class<Integer>
    private static <R> Class<R> boxed(Class<R> type) {
        return (Class<R>) MethodType.methodType(type).wrap().returnType();
    }

    /**
     * Source of time for the waits, the duration of the calls and the event timestamps. A manual
     * clock makes tests instant and exact. Default: the system clock.
     */
    public CircuitBreakerConfig withClock(Clock clock) {
        Objects.requireNonNull(clock, "clock must not be null");
        return with(changed -> changed.clock = clock);
    }

    private static void requireRate(double rate, String option) {
        if (!(rate > 0.0 && rate <= 1.0)) {
            throw new IllegalArgumentException(option + " must be between 0.0 (exclusive) and 1.0");
        }
    }

    private static void requireAtLeastOne(int value, String option) {
        if (value < 1) {
            throw new IllegalArgumentException(option + " must be >= 1");
        }
    }

    private static void requireNonNegative(Duration duration, String option) {
        Objects.requireNonNull(duration, () -> option + " must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException(option + " must be >= 0");
        }
    }

    /**
     * Fraction of failed calls that opens the circuit.
     */
    public double failureRateThreshold() {
        return values.failureRateThreshold;
    }

    /**
     * Fraction of slow calls that opens the circuit.
     */
    public double slowCallRateThreshold() {
        return values.slowCallRateThreshold;
    }

    /**
     * A call that takes longer than this is slow. Empty if no call is slow.
     */
    public Optional<Duration> slowCallDurationThreshold() {
        return Optional.ofNullable(values.slowCallDurationThreshold);
    }

    /**
     * How many of the most recent calls are used to calculate the rates.
     */
    public int slidingWindowSize() {
        return values.slidingWindowSize;
    }

    /**
     * How long the circuit stays Open before test calls are let through.
     */
    public Duration waitDurationInOpenState() {
        return values.waitDurationInOpenState;
    }

    /**
     * How many test calls are let through while HalfOpen.
     */
    public int permittedCallsInHalfOpenState() {
        return values.permittedCallsInHalfOpenState;
    }

    /**
     * How long to wait for the test calls to finish once all of them were let through.
     */
    public Duration maxWaitDurationInHalfOpenState() {
        return values.maxWaitDurationInHalfOpenState;
    }

    /**
     * Exception types that count as failures. Empty if every {@code Exception} does.
     */
    public List<Class<? extends Exception>> recordOn() {
        return values.recordOn;
    }

    /**
     * Exception types that are not recorded.
     */
    public List<Class<? extends Exception>> ignoreOn() {
        return values.ignoreOn;
    }

    /**
     * Whether a returned value is recorded as a failure, or empty if returned values are not tested.
     * The predicate accepts values of any type, and {@code null}.
     */
    public Optional<Predicate<Object>> recordOnResult() {
        return Optional.ofNullable(values.recordOnResult);
    }

    /**
     * Source of time for the waits, the duration of the calls and the event timestamps.
     */
    public Clock clock() {
        return values.clock;
    }

    /**
     * The option values. Only changed on a fresh copy, before the configuration that holds it exists.
     */
    private static final class Values {
        private double failureRateThreshold = 0.5;
        private double slowCallRateThreshold = 1.0;
        private Duration slowCallDurationThreshold; // null means no call is slow
        private int slidingWindowSize = 10;
        private Duration waitDurationInOpenState = Duration.ofSeconds(60);
        private int permittedCallsInHalfOpenState = 3;
        private Duration maxWaitDurationInHalfOpenState = Duration.ofSeconds(60);
        private List<Class<? extends Exception>> recordOn = List.of();
        private List<Class<? extends Exception>> ignoreOn = List.of();
        private Predicate<Object> recordOnResult; // null means that returned values are not tested
        private Clock clock = Clock.systemClock();

        private Values() {
        }

        private Values(Values other) {
            failureRateThreshold = other.failureRateThreshold;
            slowCallRateThreshold = other.slowCallRateThreshold;
            slowCallDurationThreshold = other.slowCallDurationThreshold;
            slidingWindowSize = other.slidingWindowSize;
            waitDurationInOpenState = other.waitDurationInOpenState;
            permittedCallsInHalfOpenState = other.permittedCallsInHalfOpenState;
            maxWaitDurationInHalfOpenState = other.maxWaitDurationInHalfOpenState;
            recordOn = other.recordOn;
            ignoreOn = other.ignoreOn;
            recordOnResult = other.recordOnResult;
            clock = other.clock;
        }
    }
}

package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.compose.PatternChain.Settings;
import io.github.teceli.resiliencia.compose.PatternChain.Shape;
import io.github.teceli.resiliencia.core.api.CancelledException;
import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.RejectedException;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadFullException;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerOpenException;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimitExceededException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@Timeout(30)
class FailureContractTest {

    private static final Duration SHORT = Duration.ofMillis(30);

    private static final Set<PatternKind> REJECTING =
            EnumSet.of(PatternKind.CIRCUIT_BREAKER, PatternKind.BULKHEAD, PatternKind.RATE_LIMITER);
    private static final Set<PatternKind> WAITING =
            EnumSet.of(PatternKind.RETRY, PatternKind.BULKHEAD, PatternKind.RATE_LIMITER);

    private static final Set<Mode> EVERY_MODE = EnumSet.allOf(Mode.class);
    private static final Set<Mode> RETURNED = EnumSet.of(Mode.OUTCOME);
    private static final Predicate<Shape> EVERY_SHAPE = shape -> true;

    private static final List<KnownViolation> KNOWN_VIOLATIONS = List.of(
            new KnownViolation(Law.NULL_OPERATION_IS_THROWN, RETURNED, EVERY_SHAPE),
            new KnownViolation(Law.EXPIRED_TIMEOUT_IS_REPORTED, RETURNED, EVERY_SHAPE),
            new KnownViolation(Law.FULL_BULKHEAD_IS_REPORTED_WHEN_TIMEOUT_EXPIRES_WAITING, EVERY_MODE, EVERY_SHAPE));

    @ParameterizedTest
    @MethodSource("cases")
    void should_reportFailureAsSpecified_when_callFails(Case testCase) throws InterruptedException {
        if (isKnownViolation(testCase)) {
            assertThatExceptionOfType(AssertionError.class)
                    .as("%s now holds, so remove it from KNOWN_VIOLATIONS", testCase)
                    .isThrownBy(testCase::verify);
        } else {
            testCase.verify();
        }
    }

    @Test
    void should_matchSomeCase_when_violationIsListedAsKnown() {
        assertThat(KNOWN_VIOLATIONS)
                .allSatisfy(violation -> assertThat(cases()).anyMatch(violation::matches));
    }

    private static boolean isKnownViolation(Case testCase) {
        return KNOWN_VIOLATIONS.stream().anyMatch(violation -> violation.matches(testCase));
    }

    static Stream<Case> cases() {
        var shapes = PatternChain.allShapes();
        return Arrays.stream(Law.values())
                .flatMap(law -> shapes.stream().filter(law.appliesTo)
                        .flatMap(shape -> law.modes.stream().map(mode -> new Case(law, shape, mode))));
    }

    record Case(Law law, Shape shape, Mode mode) {

        void verify() throws InterruptedException {
            law.check.verify(shape, mode);
        }

        @Override
        public String toString() {
            return law + " / " + shape + " / " + mode;
        }
    }

    record KnownViolation(Law law, Set<Mode> modes, Predicate<Shape> shapes) {

        boolean matches(Case testCase) {
            return law == testCase.law() && modes.contains(testCase.mode()) && shapes.test(testCase.shape());
        }
    }

    enum Mode {
        CALL {
            @Override
            <T, X extends Exception> Result run(Resilient resilient, Resilient.Operation<T, X> operation) {
                return resultOf(() -> {
                    resilient.call(operation);
                    return null;
                });
            }
        },
        OUTCOME {
            @Override
            <T, X extends Exception> Result run(Resilient resilient, Resilient.Operation<T, X> operation) {
                return resultOf(() -> switch (resilient.outcome(operation)) {
                    case Outcome.Failure<T>(Throwable cause) -> cause;
                    case Outcome.TimedOut<T> timedOut -> throw new AssertionError("got " + timedOut);
                    case Outcome.Success<T> ignored -> null;
                });
            }
        },
        ASYNC {
            @Override
            <T, X extends Exception> Result run(Resilient resilient, Resilient.Operation<T, X> operation) {
                return resultOf(() -> {
                    var future = resilient.callAsync(operation);
                    try {
                        future.get();
                        return null;
                    } catch (ExecutionException e) {
                        return e.getCause();
                    }
                });
            }
        };

        abstract <T, X extends Exception> Result run(Resilient resilient, Resilient.Operation<T, X> operation);

        boolean throwsFailures() {
            return this == CALL;
        }

        private static Result resultOf(FailureSource source) {
            try {
                var failure = source.get();
                assertThat(failure).as("reported failure").isNotNull();
                return new Result(failure, false);
            } catch (AssertionError e) {
                throw e;
            } catch (Throwable e) {
                return new Result(e, true);
            }
        }
    }

    @FunctionalInterface
    private interface FailureSource {
        Throwable get() throws Exception;
    }

    record Result(Throwable failure, boolean thrown) {}

    @FunctionalInterface
    private interface Check {
        void verify(Shape shape, Mode mode) throws InterruptedException;
    }

    enum Law {
        UNCHECKED_FAILURE_IS_UNCHANGED(shape -> true, EnumSet.allOf(Mode.class), (shape, mode) ->
                assertFailureIsUnchanged(shape, mode, new IllegalStateException("operation failed"))),

        CHECKED_FAILURE_IS_UNCHANGED(shape -> true, EnumSet.allOf(Mode.class), (shape, mode) ->
                assertFailureIsUnchanged(shape, mode, new IOException("operation failed"))),

        ERROR_IS_THROWN(shape -> true, EnumSet.of(Mode.CALL, Mode.OUTCOME), (shape, mode) -> {
            var error = new StackOverflowError("operation failed");

            var result = mode.run(shape.build(Settings.healthy()).entryPoint(), () -> {
                throw error;
            });

            assertThat(result.failure()).isSameAs(error);
            assertThat(result.thrown()).isTrue();
        }),

        NULL_OPERATION_IS_THROWN(shape -> shape.policy() || shape.kinds().size() == 1, EnumSet.allOf(Mode.class),
                (shape, mode) -> {
                    var result = mode.run(shape.build(Settings.healthy()).entryPoint(), null);

                    assertThat(result.failure()).isInstanceOf(NullPointerException.class);
                    assertThat(result.thrown()).isTrue();
                }),

        EXPIRED_TIMEOUT_IS_REPORTED(shape -> shape.contains(PatternKind.TIMEOUT), EnumSet.allOf(Mode.class),
                (shape, mode) -> {
                    var chain = shape.build(Settings.healthy().withTimeout(SHORT));

                    var result = mode.run(chain.entryPoint(), () -> blockUntilInterrupted(new CountDownLatch(1)));

                    assertThat(result.failure()).isInstanceOf(ResilientTimeoutException.class);
                    assertThat(result.thrown()).isEqualTo(mode.throwsFailures());
                }),

        REJECTION_IS_REPORTED(shape -> REJECTING.contains(shape.innermost()), EnumSet.allOf(Mode.class),
                (shape, mode) -> {
                    try (var chain = shape.build(Settings.healthy())) {
                        chain.useUpInnermost();

                        assertRejectedWithoutRunning(chain, shape.innermost(), mode);
                    }
                }),

        FULL_BULKHEAD_IS_REPORTED_WHEN_TIMEOUT_EXPIRES_WAITING(
                shape -> shape.kinds().equals(List.of(PatternKind.TIMEOUT, PatternKind.BULKHEAD)),
                EnumSet.allOf(Mode.class), (shape, mode) -> {
                    var settings = Settings.healthy().withTimeout(SHORT).withPermitWait(PatternChain.LONG);
                    try (var chain = shape.build(settings)) {
                        chain.useUpInnermost();

                        assertRejectedWithoutRunning(chain, PatternKind.BULKHEAD, mode);
                    }
                }),

        REJECTION_AFTER_A_REAL_ATTEMPT_REPORTS_THAT_ATTEMPT(
                shape -> shape.kinds().size() == 2 && shape.outermost() == PatternKind.RETRY
                        && REJECTING.contains(shape.innermost()),
                EnumSet.allOf(Mode.class), (shape, mode) -> {
                    var failure = new UncheckedIOException(new IOException("operation failed"));
                    var runs = new AtomicInteger();
                    var built = new AtomicReference<PatternChain>();
                    var settings = Settings.healthy().withOnBackoff(() -> built.get().useUpInnermost());
                    try (var chain = shape.build(settings)) {
                        built.set(chain);

                        var result = mode.run(chain.entryPoint(), () -> {
                            runs.incrementAndGet();
                            throw failure;
                        });

                        assertThat(runs).hasValue(1);
                        assertThat(result.failure()).isSameAs(failure);
                    }
                }),

        INTERRUPTED_BEFORE_THE_CALL_IS_CANCELLED(shape -> true, EnumSet.of(Mode.CALL, Mode.OUTCOME),
                (shape, mode) -> {
                    var runs = new AtomicInteger();
                    var chain = shape.build(Settings.healthy());

                    assertCancelled(new CountDownLatch(0), () -> {
                        Thread.currentThread().interrupt();
                        return mode.run(chain.entryPoint(), runs::incrementAndGet);
                    });

                    assertThat(runs).hasValue(0);
                }),

        INTERRUPTED_DURING_AN_ATTEMPT_IS_CANCELLED(shape -> true, EnumSet.of(Mode.CALL, Mode.OUTCOME),
                (shape, mode) -> {
                    var running = new CountDownLatch(1);
                    var chain = shape.build(Settings.healthy());

                    assertCancelled(running, () ->
                            mode.run(chain.entryPoint(), () -> blockUntilInterrupted(running)));
                }),

        INTERRUPTED_WHILE_WAITING_IS_CANCELLED(shape -> WAITING.contains(shape.innermost()),
                EnumSet.of(Mode.CALL, Mode.OUTCOME), (shape, mode) -> {
                    var backingOff = new CountDownLatch(1);
                    var settings = Settings.healthy()
                            .withPermitWait(PatternChain.LONG.multipliedBy(2))
                            .withBackoff(PatternChain.LONG)
                            .withOnBackoff(backingOff::countDown);
                    try (var chain = shape.build(settings)) {
                        if (shape.innermost() == PatternKind.RETRY) {
                            assertCancelled(backingOff, () -> mode.run(chain.entryPoint(),
                                    () -> sneakyThrow(new IOException("operation failed"))));
                        } else {
                            chain.useUpInnermost();
                            assertCancelled(new CountDownLatch(0), () -> mode.run(chain.entryPoint(), () -> "value"));
                        }
                    }
                });

        private final Predicate<Shape> appliesTo;
        private final Set<Mode> modes;
        private final Check check;

        Law(Predicate<Shape> appliesTo, Set<Mode> modes, Check check) {
            this.appliesTo = appliesTo;
            this.modes = modes;
            this.check = check;
        }
    }

    private static void assertFailureIsUnchanged(Shape shape, Mode mode, Exception failure) {
        var result = mode.run(shape.build(Settings.healthy()).entryPoint(), () -> sneakyThrow(failure));

        assertThat(result.failure()).isSameAs(failure);
        assertThat(result.thrown()).isEqualTo(mode.throwsFailures());
    }

    private static void assertRejectedWithoutRunning(PatternChain chain, PatternKind rejecting, Mode mode) {
        var runs = new AtomicInteger();

        var result = mode.run(chain.entryPoint(), runs::incrementAndGet);

        assertThat(runs).hasValue(0);
        assertThat(result.failure()).isInstanceOf(rejectionOf(rejecting));
        assertThat(result.thrown()).isEqualTo(mode.throwsFailures());
    }

    private static Class<? extends RejectedException> rejectionOf(PatternKind kind) {
        return switch (kind) {
            case CIRCUIT_BREAKER -> CircuitBreakerOpenException.class;
            case BULKHEAD -> BulkheadFullException.class;
            case RATE_LIMITER -> RateLimitExceededException.class;
            default -> throw new IllegalArgumentException(kind + " never rejects");
        };
    }

    private static void assertCancelled(CountDownLatch readyToInterrupt, FailureRun run) throws InterruptedException {
        var result = new AtomicReference<Result>();
        var assertionError = new AtomicReference<AssertionError>();
        var interrupted = new AtomicBoolean();
        var caller = Thread.ofVirtual().start(() -> {
            try {
                result.set(run.get());
            } catch (AssertionError e) {
                assertionError.set(e);
            }
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        assertThat(readyToInterrupt.await(5, TimeUnit.SECONDS)).isTrue();
        caller.join(Duration.ofMillis(20));
        caller.interrupt();
        caller.join();

        if (assertionError.get() != null) {
            throw assertionError.get();
        }
        assertThat(result.get().failure()).isInstanceOf(CancelledException.class);
        assertThat(interrupted).isTrue();
    }

    @FunctionalInterface
    private interface FailureRun {
        Result get();
    }

    private static String blockUntilInterrupted(CountDownLatch running) {
        running.countDown();
        try {
            Thread.sleep(PatternChain.LONG);
            return "never";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    @SuppressWarnings("unchecked") // Only the compiler sees the cast, so a checked exception is thrown as it is
    private static <T, X extends Exception> T sneakyThrow(Exception failure) throws X {
        throw (X) failure;
    }
}

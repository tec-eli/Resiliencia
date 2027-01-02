package io.github.teceli.resiliencia.patterns.circuitbreaker;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Duration;
import java.time.Instant;

/**
 * Events emitted by a CircuitBreaker. A later version can add new ones, so a {@code switch} over them needs
 * a {@code default} branch to keep compiling.
 */
public sealed interface CircuitBreakerEvent extends ResilienceEvent {

    @Override
    default String patternName() {
        return "circuit-breaker";
    }

    /**
     * Why the circuit opened. A later version can add new reasons, so a {@code switch} over them needs a
     * {@code default} branch to keep compiling.
     */
    enum Reason {
        /** The failure rate of the sliding window reached its threshold. */
        FAILURE_RATE_EXCEEDED,
        /** The rate of slow calls reached its threshold. */
        SLOW_CALL_RATE_EXCEEDED,
        /** A test call failed while the circuit was HalfOpen. */
        TEST_CALL_FAILED,
        /** The test calls of a HalfOpen circuit did not finish in time. */
        HALF_OPEN_TIMEOUT
    }

    /**
     * The state of the circuit that rejected a call. A later version can add new ones, so a {@code switch}
     * over them needs a {@code default} branch to keep compiling.
     */
    enum RejectingPhase {
        /** The wait before the next test call had not passed yet. */
        OPEN,
        /** Every permitted test call had already been let through. */
        HALF_OPEN
    }

    /**
     * The circuit moved to Open.
     */
    final class Opened implements CircuitBreakerEvent {

        private final Instant timestamp;
        private final String name;
        private final Reason reason;

        Opened(Instant timestamp, String name, Reason reason) {
            this.timestamp = timestamp;
            this.name = name;
            this.reason = reason;
        }

        @Override
        public Instant timestamp() {
            return timestamp;
        }

        @Override
        public String name() {
            return name;
        }

        /**
         * Why it opened.
         */
        public Reason reason() {
            return reason;
        }

        @Override
        public String toString() {
            return "Opened[timestamp=" + timestamp + ", name=" + name + ", reason=" + reason + "]";
        }
    }

    /**
     * The circuit moved to Closed.
     */
    final class Closed implements CircuitBreakerEvent {

        private final Instant timestamp;
        private final String name;
        private final int successfulTestCalls;

        Closed(Instant timestamp, String name, int successfulTestCalls) {
            this.timestamp = timestamp;
            this.name = name;
            this.successfulTestCalls = successfulTestCalls;
        }

        @Override
        public Instant timestamp() {
            return timestamp;
        }

        @Override
        public String name() {
            return name;
        }

        /**
         * How many test calls succeeded while it was HalfOpen.
         */
        public int successfulTestCalls() {
            return successfulTestCalls;
        }

        @Override
        public String toString() {
            return "Closed[timestamp=" + timestamp + ", name=" + name
                    + ", successfulTestCalls=" + successfulTestCalls + "]";
        }
    }

    /**
     * The circuit moved to HalfOpen.
     */
    final class HalfOpened implements CircuitBreakerEvent {

        private final Instant timestamp;
        private final String name;

        HalfOpened(Instant timestamp, String name) {
            this.timestamp = timestamp;
            this.name = name;
        }

        @Override
        public Instant timestamp() {
            return timestamp;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String toString() {
            return "HalfOpened[timestamp=" + timestamp + ", name=" + name + "]";
        }
    }

    /**
     * A call ran and was recorded. Ignored and cancelled calls are not.
     */
    final class CallRecorded implements CircuitBreakerEvent {

        private final Instant timestamp;
        private final String name;
        private final boolean successful;
        private final Duration elapsed;
        private final double failureRate;

        CallRecorded(Instant timestamp, String name, boolean successful, Duration elapsed, double failureRate) {
            this.timestamp = timestamp;
            this.name = name;
            this.successful = successful;
            this.elapsed = elapsed;
            this.failureRate = failureRate;
        }

        @Override
        public Instant timestamp() {
            return timestamp;
        }

        @Override
        public String name() {
            return name;
        }

        /**
         * Whether the call was recorded as successful.
         */
        public boolean successful() {
            return successful;
        }

        /**
         * How long the call took.
         */
        public Duration elapsed() {
            return elapsed;
        }

        /**
         * The failure rate of the sliding window after this call, between 0.0 and 1.0.
         */
        public double failureRate() {
            return failureRate;
        }

        @Override
        public String toString() {
            return "CallRecorded[timestamp=" + timestamp + ", name=" + name
                    + ", successful=" + successful
                    + ", elapsed=" + elapsed
                    + ", failureRate=" + failureRate + "]";
        }
    }

    /**
     * A call was rejected without running.
     */
    final class Rejected implements CircuitBreakerEvent {

        private final Instant timestamp;
        private final String name;
        private final RejectingPhase phase;

        Rejected(Instant timestamp, String name, RejectingPhase phase) {
            this.timestamp = timestamp;
            this.name = name;
            this.phase = phase;
        }

        @Override
        public Instant timestamp() {
            return timestamp;
        }

        @Override
        public String name() {
            return name;
        }

        /**
         * The state that rejected it.
         */
        public RejectingPhase phase() {
            return phase;
        }

        @Override
        public String toString() {
            return "Rejected[timestamp=" + timestamp + ", name=" + name + ", phase=" + phase + "]";
        }
    }
}

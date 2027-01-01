package io.github.teceli.resiliencia.patterns.circuitbreaker;

import java.time.Duration;
import java.time.Instant;

/**
 * The state of a circuit at a point in time. Closed, Open and HalfOpen are the only possible states,
 * so a {@code switch} over them is exhaustive. A later version can add more data to each one.
 */
public sealed interface CircuitState {

    /**
     * Calls pass through normally while their outcomes are recorded in the sliding window.
     */
    final class Closed implements CircuitState {

        Closed() {
        }

        @Override
        public String toString() {
            return "Closed[]";
        }
    }

    /**
     * Calls are rejected immediately.
     */
    final class Open implements CircuitState {

        private final Instant openedAt;
        private final Duration remainingWait;

        Open(Instant openedAt, Duration remainingWait) {
            if (remainingWait.isNegative()) {
                throw new IllegalArgumentException("remainingWait must not be negative");
            }
            this.openedAt = openedAt;
            this.remainingWait = remainingWait;
        }

        /**
         * When the circuit opened.
         */
        public Instant openedAt() {
            return openedAt;
        }

        /**
         * How much longer the circuit stays Open before a test call is let through. Never negative.
         */
        public Duration remainingWait() {
            return remainingWait;
        }

        @Override
        public String toString() {
            return "Open[openedAt=" + openedAt + ", remainingWait=" + remainingWait + "]";
        }
    }

    /**
     * A limited number of test calls are let through to probe whether the downstream has recovered.
     */
    final class HalfOpen implements CircuitState {

        private final int permitsIssued;
        private final int successfulTestCalls;

        HalfOpen(int permitsIssued, int successfulTestCalls) {
            this.permitsIssued = permitsIssued;
            this.successfulTestCalls = successfulTestCalls;
        }

        /**
         * How many test calls were let through so far.
         */
        public int permitsIssued() {
            return permitsIssued;
        }

        /**
         * How many of those test calls succeeded.
         */
        public int successfulTestCalls() {
            return successfulTestCalls;
        }

        @Override
        public String toString() {
            return "HalfOpen[permitsIssued=" + permitsIssued + ", successfulTestCalls=" + successfulTestCalls + "]";
        }
    }
}

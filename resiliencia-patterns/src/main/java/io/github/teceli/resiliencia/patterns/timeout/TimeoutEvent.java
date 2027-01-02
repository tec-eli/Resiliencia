package io.github.teceli.resiliencia.patterns.timeout;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Duration;
import java.time.Instant;

/**
 * Events emitted by a Timeout. A later version can add new ones, so a {@code switch} over them needs
 * a {@code default} branch to keep compiling.
 */
public sealed interface TimeoutEvent extends ResilienceEvent {

    @Override
    default String patternName() {
        return "timeout";
    }

    /**
     * The operation completed within the limit.
     */
    final class Succeeded implements TimeoutEvent {

        private final Instant timestamp;
        private final String name;
        private final Duration elapsed;

        Succeeded(Instant timestamp, String name, Duration elapsed) {
            this.timestamp = timestamp;
            this.name = name;
            this.elapsed = elapsed;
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
         * How long the operation took.
         */
        public Duration elapsed() {
            return elapsed;
        }

        @Override
        public String toString() {
            return "Succeeded[timestamp=" + timestamp + ", name=" + name + ", elapsed=" + elapsed + "]";
        }
    }

    /**
     * The operation threw within the limit.
     */
    final class Failed implements TimeoutEvent {

        private final Instant timestamp;
        private final String name;
        private final Throwable failure;

        Failed(Instant timestamp, String name, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.failure = failure;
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
         * The exception thrown.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "Failed[timestamp=" + timestamp + ", name=" + name + ", failure=" + failure + "]";
        }
    }

    /**
     * The limit passed before the operation finished.
     */
    final class TimedOut implements TimeoutEvent {

        private final Instant timestamp;
        private final String name;
        private final Duration timeout;

        TimedOut(Instant timestamp, String name, Duration timeout) {
            this.timestamp = timestamp;
            this.name = name;
            this.timeout = timeout;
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
         * The limit that passed.
         */
        public Duration timeout() {
            return timeout;
        }

        @Override
        public String toString() {
            return "TimedOut[timestamp=" + timestamp + ", name=" + name + ", timeout=" + timeout + "]";
        }
    }

    /**
     * An operation that had timed out completed later. Its result was discarded.
     */
    final class AbandonedWorkerSucceeded implements TimeoutEvent {

        private final Instant timestamp;
        private final String name;

        AbandonedWorkerSucceeded(Instant timestamp, String name) {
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
            return "AbandonedWorkerSucceeded[timestamp=" + timestamp + ", name=" + name + "]";
        }
    }

    /**
     * An operation that had timed out threw later.
     */
    final class AbandonedWorkerFailed implements TimeoutEvent {

        private final Instant timestamp;
        private final String name;
        private final Throwable failure;

        AbandonedWorkerFailed(Instant timestamp, String name, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.failure = failure;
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
         * The exception thrown.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "AbandonedWorkerFailed[timestamp=" + timestamp + ", name=" + name + ", failure=" + failure + "]";
        }
    }
}

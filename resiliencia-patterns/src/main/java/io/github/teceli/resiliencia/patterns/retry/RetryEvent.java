package io.github.teceli.resiliencia.patterns.retry;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Instant;

/**
 * Events emitted by a Retry. A later version can add new ones, so a {@code switch} over them needs
 * a {@code default} branch to keep compiling.
 */
public sealed interface RetryEvent extends ResilienceEvent {

    @Override
    default String patternName() {
        return "retry";
    }

    /**
     * An attempt failed.
     */
    final class AttemptFailed implements RetryEvent {

        private final Instant timestamp;
        private final String name;
        private final int attempt;
        private final Throwable failure;

        AttemptFailed(Instant timestamp, String name, int attempt, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.attempt = attempt;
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
         * The number of the attempt this event refers to, starting at 1.
         */
        public int attempt() {
            return attempt;
        }

        /**
         * The exception thrown.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "AttemptFailed[timestamp=" + timestamp + ", name=" + name
                    + ", attempt=" + attempt
                    + ", failure=" + failure + "]";
        }
    }

    /**
     * The call succeeded.
     */
    final class Succeeded implements RetryEvent {

        private final Instant timestamp;
        private final String name;
        private final int attempt;

        Succeeded(Instant timestamp, String name, int attempt) {
            this.timestamp = timestamp;
            this.name = name;
            this.attempt = attempt;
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
         * How many attempts were made, including the first one.
         */
        public int attempt() {
            return attempt;
        }

        @Override
        public String toString() {
            return "Succeeded[timestamp=" + timestamp + ", name=" + name + ", attempt=" + attempt + "]";
        }
    }

    /**
     * The loop stopped because no attempts were left or a deadline was reached.
     */
    final class Exhausted implements RetryEvent {

        private final Instant timestamp;
        private final String name;
        private final int attempt;
        private final Throwable failure;

        Exhausted(Instant timestamp, String name, int attempt, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.attempt = attempt;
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
         * How many attempts were made, including the first one.
         */
        public int attempt() {
            return attempt;
        }

        /**
         * The failure of the last attempt. If it was a rejection and an earlier attempt ran, the caller gets the
         * failure of that earlier attempt instead.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "Exhausted[timestamp=" + timestamp + ", name=" + name
                    + ", attempt=" + attempt
                    + ", failure=" + failure + "]";
        }
    }

    /**
     * The loop stopped because the failure is not one to retry. The operation ran, unless an inner pattern
     * rejected the attempt.
     */
    final class NotRetryable implements RetryEvent {

        private final Instant timestamp;
        private final String name;
        private final int attempt;
        private final Throwable failure;

        NotRetryable(Instant timestamp, String name, int attempt, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.attempt = attempt;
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
         * How many attempts were made, including the first one.
         */
        public int attempt() {
            return attempt;
        }

        /**
         * The failure that was not retried. If it was a rejection and an earlier attempt ran, the caller gets the
         * failure of that earlier attempt instead.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "NotRetryable[timestamp=" + timestamp + ", name=" + name
                    + ", attempt=" + attempt
                    + ", failure=" + failure + "]";
        }
    }

    /**
     * The call was cancelled during an attempt or a backoff.
     */
    final class Interrupted implements RetryEvent {

        private final Instant timestamp;
        private final String name;
        private final int attempt;
        private final Throwable failure;

        Interrupted(Instant timestamp, String name, int attempt, Throwable failure) {
            this.timestamp = timestamp;
            this.name = name;
            this.attempt = attempt;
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
         * How many attempts were made, including the first one.
         */
        public int attempt() {
            return attempt;
        }

        /**
         * The failure of the last attempt.
         */
        public Throwable failure() {
            return failure;
        }

        @Override
        public String toString() {
            return "Interrupted[timestamp=" + timestamp + ", name=" + name
                    + ", attempt=" + attempt
                    + ", failure=" + failure + "]";
        }
    }
}

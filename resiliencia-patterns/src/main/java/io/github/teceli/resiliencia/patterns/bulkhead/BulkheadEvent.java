package io.github.teceli.resiliencia.patterns.bulkhead;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Duration;
import java.time.Instant;

/**
 * Events emitted by a Bulkhead. A later version can add new ones, so a {@code switch} over them needs
 * a {@code default} branch to keep compiling.
 */
public sealed interface BulkheadEvent extends ResilienceEvent {

    @Override
    default String patternName() {
        return "bulkhead";
    }

    /**
     * A call got a permit.
     */
    final class Permitted implements BulkheadEvent {

        private final Instant timestamp;
        private final String name;
        private final int activeCalls;

        Permitted(Instant timestamp, String name, int activeCalls) {
            this.timestamp = timestamp;
            this.name = name;
            this.activeCalls = activeCalls;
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
         * How many calls held a permit, including this one.
         */
        public int activeCalls() {
            return activeCalls;
        }

        @Override
        public String toString() {
            return "Permitted[timestamp=" + timestamp + ", name=" + name + ", activeCalls=" + activeCalls + "]";
        }
    }

    /**
     * A call was rejected without running, because no permit was available.
     */
    final class Rejected implements BulkheadEvent {

        private final Instant timestamp;
        private final String name;
        private final int maxConcurrentCalls;
        private final Duration maxWait;

        Rejected(Instant timestamp, String name, int maxConcurrentCalls, Duration maxWait) {
            this.timestamp = timestamp;
            this.name = name;
            this.maxConcurrentCalls = maxConcurrentCalls;
            this.maxWait = maxWait;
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
         * The limit that was reached.
         */
        public int maxConcurrentCalls() {
            return maxConcurrentCalls;
        }

        /**
         * How long the call was allowed to wait for a permit.
         */
        public Duration maxWait() {
            return maxWait;
        }

        @Override
        public String toString() {
            return "Rejected[timestamp=" + timestamp + ", name=" + name
                    + ", maxConcurrentCalls=" + maxConcurrentCalls
                    + ", maxWait=" + maxWait + "]";
        }
    }

    /**
     * A call returned its permit, whether it succeeded or failed.
     */
    final class Finished implements BulkheadEvent {

        private final Instant timestamp;
        private final String name;
        private final int activeCalls;

        Finished(Instant timestamp, String name, int activeCalls) {
            this.timestamp = timestamp;
            this.name = name;
            this.activeCalls = activeCalls;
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
         * How many calls still held a permit.
         */
        public int activeCalls() {
            return activeCalls;
        }

        @Override
        public String toString() {
            return "Finished[timestamp=" + timestamp + ", name=" + name + ", activeCalls=" + activeCalls + "]";
        }
    }
}

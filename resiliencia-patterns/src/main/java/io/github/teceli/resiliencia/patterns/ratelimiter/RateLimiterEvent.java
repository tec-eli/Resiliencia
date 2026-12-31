package io.github.teceli.resiliencia.patterns.ratelimiter;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Duration;
import java.time.Instant;

/**
 * Events emitted by a RateLimiter. A later version can add new ones, so a {@code switch} over them needs
 * a {@code default} branch to keep compiling.
 */
public sealed interface RateLimiterEvent extends ResilienceEvent {

    @Override
    default String patternName() {
        return "rate-limiter";
    }

    /**
     * A call was let through.
     */
    final class Permitted implements RateLimiterEvent {

        private final Instant timestamp;
        private final String name;
        private final int remainingPermits;

        Permitted(Instant timestamp, String name, int remainingPermits) {
            this.timestamp = timestamp;
            this.name = name;
            this.remainingPermits = remainingPermits;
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
         * How many calls were left in the current period.
         */
        public int remainingPermits() {
            return remainingPermits;
        }

        @Override
        public String toString() {
            return "Permitted[timestamp=" + timestamp + ", name=" + name
                    + ", remainingPermits=" + remainingPermits + "]";
        }
    }

    /**
     * A call was rejected without running, because the limit was reached.
     */
    final class Rejected implements RateLimiterEvent {

        private final Instant timestamp;
        private final String name;
        private final Duration estimatedWait;

        Rejected(Instant timestamp, String name, Duration estimatedWait) {
            this.timestamp = timestamp;
            this.name = name;
            this.estimatedWait = estimatedWait;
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
         * How long until the next period starts.
         */
        public Duration estimatedWait() {
            return estimatedWait;
        }

        @Override
        public String toString() {
            return "Rejected[timestamp=" + timestamp + ", name=" + name + ", estimatedWait=" + estimatedWait + "]";
        }
    }
}

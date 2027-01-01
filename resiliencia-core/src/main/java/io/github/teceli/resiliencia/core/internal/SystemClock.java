package io.github.teceli.resiliencia.core.internal;

import io.github.teceli.resiliencia.core.spi.Clock;

import java.time.Duration;
import java.time.Instant;

/**
 * Default {@link Clock} implementation, backed by the system wall clock.
 * In a package that is not exported: obtain it via {@link Clock#systemClock()}.
 */
public final class SystemClock implements Clock {

    public static final Clock INSTANCE = new SystemClock();

    private SystemClock() {}

    @Override
    public Instant instant() {
        return Instant.now();
    }

    @Override
    public long nanoTime() {
        return System.nanoTime();
    }

    @Override
    public void sleep(Duration duration) throws InterruptedException {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        Thread.sleep(duration);
    }
}

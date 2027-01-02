package io.github.teceli.resiliencia.core.spi;

import java.time.Instant;

/**
 * Something that happened inside a pattern, reported for metrics, logs and other observers. Custom
 * patterns can define their own events.
 */
public interface ResilienceEvent {

    /**
     * When it happened, according to the clock of the pattern.
     */
    Instant timestamp();

    /**
     * The type of the pattern, such as "retry" or "circuit-breaker".
     */
    String patternName();

    /**
     * The name of the pattern instance that emitted the event.
     */
    String name();
}

package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.time.Instant;

/**
 * A pattern ordering that is allowed but easy to get wrong. The same problem is also logged as a warning.
 * Orderings that are rejected outright never produce this event.
 *
 * @param outer        the kind of the pattern sitting further out in the chain
 * @param inner        the kind of the pattern being added, sitting further in
 * @param problem      human-readable description of why this ordering is a footgun
 * @param suggestedFix human-readable suggestion for how to avoid it
 */
public record PolicyValidationWarning(Instant timestamp, PatternKind outer, PatternKind inner, String problem,
                                       String suggestedFix) implements ResilienceEvent {

    @Override
    public String patternName() {
        return "policy";
    }
}

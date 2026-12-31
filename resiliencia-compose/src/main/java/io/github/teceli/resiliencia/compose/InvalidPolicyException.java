package io.github.teceli.resiliencia.compose;

import java.io.Serial;
import java.util.Objects;

/**
 * Thrown when a Policy cannot be built, for example because it has no patterns or their order breaks
 * the guarantee of one of them. It reports a programming error and never the result of a call, so it
 * is not a {@code ResilientException}.
 */
public final class InvalidPolicyException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String suggestedFix;

    public InvalidPolicyException(String problem, String suggestedFix) {
        super(Objects.requireNonNull(problem, "problem must not be null"));
        this.suggestedFix = Objects.requireNonNull(suggestedFix, "suggestedFix must not be null");
    }

    /**
     * A human-readable suggestion for how to fix the invalid configuration.
     */
    public String suggestedFix() {
        return suggestedFix;
    }
}

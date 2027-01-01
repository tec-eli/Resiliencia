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

    /**
     * The message has both parts, because this exception is often only seen in a stack trace.
     *
     * @param problem      what is wrong, without a final period
     * @param suggestedFix how to fix it, without a final period
     */
    public InvalidPolicyException(String problem, String suggestedFix) {
        super(Objects.requireNonNull(problem, "problem must not be null") + ". "
                + Objects.requireNonNull(suggestedFix, "suggestedFix must not be null") + ".");
        this.suggestedFix = suggestedFix;
    }

    /**
     * A human-readable suggestion for how to fix the invalid configuration.
     */
    public String suggestedFix() {
        return suggestedFix;
    }
}

package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.ResilientException;

import java.io.Serial;

/**
 * Thrown when a Policy is constructed with an invalid configuration (e.g. no patterns).
 * Carries a description of the problem and a suggestion for how to resolve it.
 */
public final class InvalidPolicyException extends ResilientException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String suggestedFix;

    public InvalidPolicyException(String problem, String suggestedFix) {
        super(problem);
        this.suggestedFix = suggestedFix;
    }

    /**
     * A human-readable suggestion for how to fix the invalid configuration.
     */
    public String suggestedFix() {
        return suggestedFix;
    }
}

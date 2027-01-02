package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;

/**
 * An order of patterns that is valid but often a mistake. It is also logged when the Policy is built.
 */
public final class PolicyValidationWarning {

    private final PatternKind outer;
    private final PatternKind inner;
    private final String problem;
    private final String suggestedFix;

    PolicyValidationWarning(PatternKind outer, PatternKind inner, String problem, String suggestedFix) {
        this.outer = outer;
        this.inner = inner;
        this.problem = problem;
        this.suggestedFix = suggestedFix;
    }

    /**
     * The kind of the pattern further out in the chain.
     */
    public PatternKind outer() {
        return outer;
    }

    /**
     * The kind of the pattern further in, closer to the operation.
     */
    public PatternKind inner() {
        return inner;
    }

    /**
     * Why this order is often a mistake.
     */
    public String problem() {
        return problem;
    }

    /**
     * How to avoid it.
     */
    public String suggestedFix() {
        return suggestedFix;
    }

    @Override
    public String toString() {
        return problem + ". " + suggestedFix + ".";
    }
}

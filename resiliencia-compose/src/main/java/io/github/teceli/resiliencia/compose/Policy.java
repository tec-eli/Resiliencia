package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.ComposedOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Several resilience patterns combined into one. The first pattern passed to {@link #compose} is the
 * outermost layer and runs first; each one added with {@link #and} goes inside all the previous ones,
 * closer to the operation.
 *
 * <p>For example, {@code Policy.compose(retry).and(circuitBreaker)} checks the circuit again on every
 * attempt, because the circuit breaker is inside the retry.
 *
 * <p>The order matters, so it is validated while the Policy is built. An order that breaks the
 * guarantee of a pattern is rejected, and one that is valid but often a mistake is logged and kept in
 * {@link #warnings()}. The order of a chain is never changed silently.
 *
 * <p>Each layer sees what the layer inside it returns or throws, and a Policy adds no exception of its
 * own to a call.
 */
public final class Policy extends Resilient {
    private static final Logger log = LoggerFactory.getLogger(Policy.class);
    private static final String PATTERN_MUST_NOT_BE_NULL = "Pattern must not be null";

    /**
     * An order of two kinds of pattern to flag: {@code outer} anywhere further out in the chain than
     * {@code inner}, not necessarily next to it. An ERROR rejects the chain and a WARN only reports
     * it, unless {@code suppressWhen} matches the inner pattern.
     *
     * To flag another order, add an entry to {@link #ORDERING_RULES}; no other code needs to change.
     */
    private record OrderingRule(PatternKind outer, PatternKind inner, Severity severity,
                                String problem, String suggestedFix, Predicate<Resilient> suppressWhen) {
        enum Severity { ERROR, WARN }
    }

    private static final Predicate<Resilient> NEVER_SUPPRESS = pattern -> false;

    private static final List<OrderingRule> ORDERING_RULES = List.of(
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.TIMEOUT, OrderingRule.Severity.ERROR,
                    "Bulkhead wraps Timeout: when the timeout expires, the permit is released while the "
                            + "operation may still be running, so more calls than the limit can run at once",
                    "Compose Timeout before Bulkhead, e.g. Policy.compose(timeout).and(bulkhead), or use "
                            + "Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.CIRCUIT_BREAKER, OrderingRule.Severity.WARN,
                    "Bulkhead wraps CircuitBreaker: calls that an open circuit will reject use up a permit first",
                    "Compose CircuitBreaker before Bulkhead, e.g. Policy.compose(circuitBreaker).and(bulkhead), "
                            + "or use Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.RATE_LIMITER, OrderingRule.Severity.WARN,
                    "Bulkhead wraps RateLimiter: calls that the rate limit will reject or delay use up a permit "
                            + "first",
                    "Compose RateLimiter before Bulkhead, e.g. Policy.compose(rateLimiter).and(bulkhead), or "
                            + "use Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.RETRY, OrderingRule.Severity.WARN,
                    "Bulkhead wraps Retry: a call keeps its permit while it waits to retry, so a few failing calls "
                            + "can fill the Bulkhead without doing anything",
                    "Compose Retry before Bulkhead, e.g. Policy.compose(retry).and(bulkhead), or use "
                            + "Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.TIMEOUT, PatternKind.RETRY, OrderingRule.Severity.WARN,
                    "Timeout wraps Retry: the limit covers all the attempts and waits together, so the retry "
                            + "loop can be cut off in the middle",
                    "For a limit per attempt, compose Retry before Timeout, e.g. "
                            + "Policy.compose(retry).and(timeout), or use Policy.useOptimumOrder(...). To limit "
                            + "the whole loop, configure an overall deadline on the Retry, which also silences "
                            + "this warning",
                    Resilient::hasOwnDeadline),
            new OrderingRule(PatternKind.RETRY, PatternKind.RETRY, OrderingRule.Severity.WARN,
                    "Retry wraps Retry: the attempts multiply, so two retries of 3 attempts can make 9 calls",
                    "Keep a single Retry in the chain",
                    NEVER_SUPPRESS));

    /** Not an ordering rule: two Timeouts are only a mistake if there is nothing between them. */
    private static final PolicyValidationWarning REDUNDANT_TIMEOUT = new PolicyValidationWarning(
            PatternKind.TIMEOUT, PatternKind.TIMEOUT,
            "Timeout directly wraps Timeout: both measure the same, so only the shorter one has any effect",
            "Keep only the shorter one. To also limit all the attempts of a Retry, configure an overall deadline "
                    + "on it, or compose the longer Timeout outside, e.g. "
                    + "Policy.compose(total).and(retry).and(perAttempt)");

    private final List<Resilient> patterns;
    private final List<PolicyValidationWarning> warnings;

    /** Outermost first. Never contains a Policy: a nested one is replaced by its patterns. */
    private Policy(List<Resilient> patterns, List<PolicyValidationWarning> warnings) {
        this.patterns = List.copyOf(patterns);
        this.warnings = List.copyOf(warnings);
    }

    /**
     * A policy with a single pattern, which becomes the outermost layer.
     */
    public static Policy compose(Resilient outermost) {
        Objects.requireNonNull(outermost, PATTERN_MUST_NOT_BE_NULL);
        return new Policy(flatten(outermost), warningsOf(outermost));
    }

    /**
     * A new policy with one more pattern, which becomes the innermost layer. This policy does not
     * change.
     *
     * <p>The new pattern is checked against every pattern already in the chain, not only the last
     * one, including those inside a nested Policy.
     *
     * @throws InvalidPolicyException if a Bulkhead would wrap a Timeout, or if this same instance of a
     *                                built-in pattern is already in the chain
     */
    public Policy and(Resilient inner) {
        Objects.requireNonNull(inner, PATTERN_MUST_NOT_BE_NULL);
        var newWarnings = new ArrayList<>(warnings);
        newWarnings.addAll(warningsOf(inner));
        newWarnings.addAll(validateOrdering(inner));
        var newPatterns = new ArrayList<>(patterns);
        newPatterns.addAll(flatten(inner));
        return new Policy(newPatterns, newWarnings);
    }

    /**
     * A policy with the given patterns in the recommended order for outgoing calls, whatever order
     * they are passed in. From the outside in: Retry, CircuitBreaker, RateLimiter, Timeout, Bulkhead,
     * and then any custom pattern. Patterns of the same kind keep the order they were passed in.
     *
     * <p>Two Timeouts therefore end up next to each other, inside the Retry, and only the shorter one has
     * any effect, which is reported as a warning. To limit all the attempts together, set an overall
     * deadline on the Retry.
     *
     * <p>To limit incoming calls, compose the RateLimiter outermost by hand instead.
     *
     * @throws InvalidPolicyException if there are no patterns, if one of them is a Policy, which already
     *                                has an order that would have to be changed, or if the same instance
     *                                of a built-in pattern is passed twice
     */
    public static Policy useOptimumOrder(Resilient... patterns) {
        Objects.requireNonNull(patterns, PATTERN_MUST_NOT_BE_NULL);
        if (patterns.length == 0) {
            throw new InvalidPolicyException(
                    "Policy must have at least one pattern",
                    "Call Policy.useOptimumOrder(patterns) with at least one Resilient pattern");
        }
        var sorted = new ArrayList<Resilient>(patterns.length);
        for (var pattern : patterns) {
            Objects.requireNonNull(pattern, PATTERN_MUST_NOT_BE_NULL);
            if (pattern instanceof Policy) {
                throw new InvalidPolicyException(
                        "useOptimumOrder cannot sort a Policy, because its patterns already have an order",
                        "Pass its patterns one by one, or combine it with Policy.compose(...).and(...)");
            }
            sorted.add(pattern);
        }
        sorted.sort(Comparator.comparingInt(pattern -> optimumOrderRank(pattern.patternKind())));

        var policy = compose(sorted.getFirst());
        for (var pattern : sorted.subList(1, sorted.size())) {
            policy = policy.and(pattern);
        }
        return policy;
    }

    /**
     * Position of each kind of pattern in the recommended order; lower means further out.
     */
    private static int optimumOrderRank(PatternKind kind) {
        return switch (kind) {
            case RETRY -> 0;
            case CIRCUIT_BREAKER -> 1;
            case RATE_LIMITER -> 2;
            case TIMEOUT -> 3;
            case BULKHEAD -> 4;
            // Nothing is known about a custom pattern, so every other guarantee applies around it.
            case CUSTOM -> 5;
        };
    }

    /**
     * The orders in this chain that are valid but often a mistake, including those of nested
     * policies. Empty if there are none. Each one was also logged when it was found.
     */
    public List<PolicyValidationWarning> warnings() {
        return warnings;
    }

    private static List<PolicyValidationWarning> warningsOf(Resilient pattern) {
        return pattern instanceof Policy nested ? nested.warnings : List.of();
    }

    /**
     * Checks what is being added against every pattern already in the chain and returns the new
     * warnings. Each pattern of a nested Policy is checked on its own, so nesting reports the same as
     * a flat chain.
     */
    private List<PolicyValidationWarning> validateOrdering(Resilient added) {
        var outerKinds = patterns.stream().map(Resilient::patternKind).collect(Collectors.toSet());
        var found = new ArrayList<PolicyValidationWarning>();
        if (isTimeout(patterns.getLast()) && isTimeout(flatten(added).getFirst())) {
            found.add(REDUNDANT_TIMEOUT);
        }

        for (var inner : flatten(added)) {
            rejectRepeated(inner);
            for (var rule : ORDERING_RULES) {
                if (rule.inner() != inner.patternKind() || !outerKinds.contains(rule.outer())) {
                    continue;
                }
                if (rule.severity() == OrderingRule.Severity.ERROR) {
                    throw new InvalidPolicyException(rule.problem(), rule.suggestedFix());
                }
                if (!rule.suppressWhen().test(inner)) {
                    found.add(new PolicyValidationWarning(
                            rule.outer(), rule.inner(), rule.problem(), rule.suggestedFix()));
                }
            }
        }
        // Logged only once no rule has rejected the chain.
        found.forEach(warning -> log.warn("{}. {}.", warning.problem(), warning.suggestedFix()));
        return found;
    }

    /**
     * Rejects an instance already present in the chain. Each call would go through its state twice: it
     * would take two permits of one limit, or keep a circuit from ever closing again. Two instances of
     * the same kind are fine. So is repeating a custom pattern, because it may have no state.
     */
    private void rejectRepeated(Resilient added) {
        if (added.patternKind() != PatternKind.CUSTOM && patterns.stream().anyMatch(pattern -> pattern == added)) {
            throw new InvalidPolicyException(
                    "The same " + added.patternName() + " instance is twice in the chain, so each call would go "
                            + "through it twice",
                    "Keep it only once, or create another instance if the chain needs two");
        }
    }

    private static boolean isTimeout(Resilient pattern) {
        return pattern.patternKind() == PatternKind.TIMEOUT;
    }

    private static List<Resilient> flatten(Resilient pattern) {
        return pattern instanceof Policy nested ? nested.patterns : List.of(pattern);
    }

    @Override
    public String patternName() {
        return "policy";
    }

    /**
     * Whether any pattern in this chain has a limit for all its attempts together, such as a Retry with an
     * overall deadline. A Timeout in the chain does not count.
     */
    @Override
    public boolean hasOwnDeadline() {
        return patterns.stream().anyMatch(Resilient::hasOwnDeadline);
    }

    @Override
    public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
        Objects.requireNonNull(operation, "operation must not be null");
        return buildChain(operation, 0).execute();
    }

    /**
     * Wraps the operation in each pattern from the given index on, the first one outermost.
     */
    private <T, X extends Exception> Operation<T, X> buildChain(Operation<T, X> operation, int patternIndex) {
        if (patternIndex == patterns.size()) {
            return operation;
        }
        var pattern = patterns.get(patternIndex);
        var next = buildChain(operation, patternIndex + 1);
        return new Layer<>(pattern, next);
    }

    /** One pattern of the chain and what it runs: the next pattern, or the operation itself. */
    private record Layer<T, X extends Exception>(Resilient pattern, Operation<T, X> next)
            implements ComposedOperation<T, X> {

        @Override
        public T execute() throws X {
            return pattern.call(next);
        }

        @Override
        public boolean goesThrough(PatternKind kind) {
            return pattern.patternKind() == kind
                    || next instanceof ComposedOperation<T, X> composed && composed.goesThrough(kind);
        }
    }
}

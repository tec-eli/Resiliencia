package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.Outcome;
import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.api.ResilientException;
import io.github.teceli.resiliencia.core.api.ResilientTimeoutException;
import io.github.teceli.resiliencia.core.api.RetryException;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Fluent composition of multiple resilience patterns.
 * The first pattern passed to {@link #compose} is the outermost layer, invoked first.
 * Each pattern added via {@link #and} becomes the new innermost layer, closer to the operation
 * than every pattern added before it.
 *
 * Example: Policy.compose(retry).call(op) executes op with retry protection.
 * Example: Policy.compose(circuitBreaker).and(retry).call(op) checks the circuit breaker first;
 * retry sits inside it, closest to the operation.
 */
public final class Policy<T> implements Resilient<T> {
    private static final Logger log = LoggerFactory.getLogger(Policy.class);
    private static final String PATTERN_MUST_NOT_BE_NULL = "Pattern must not be null";

    /**
     * A known-bad ordering of two pattern kinds: {@code outer} sitting anywhere further out in
     * the chain than {@code inner} — not necessarily adjacent, other patterns may sit between
     * them. ERROR rules reject construction with {@link InvalidPolicyException}; WARN rules log
     * and let construction proceed, unless {@code suppressWhen} matches the pattern instance
     * being added (e.g. a Retry that already bounds its own total duration).
     *
     * Extension point: to flag a new ordering, add an entry to {@link #ORDERING_RULES}; no other
     * code needs to change.
     */
    private record OrderingRule(PatternKind outer, PatternKind inner, Severity severity,
                                String problem, String suggestedFix, Predicate<Resilient<?>> suppressWhen) {
        enum Severity { ERROR, WARN }
    }

    private static final Predicate<Resilient<?>> NEVER_SUPPRESS = pattern -> false;

    private static final List<OrderingRule> ORDERING_RULES = List.of(
            new OrderingRule(PatternKind.RETRY, PatternKind.CIRCUIT_BREAKER, OrderingRule.Severity.ERROR,
                    "Retry wraps CircuitBreaker: the retry loop would burn its attempt budget against an "
                            + "already-open circuit, which fails fast on every attempt — no legitimate use case",
                    "Compose CircuitBreaker before Retry so the circuit is checked outside the retry loop, "
                            + "e.g. Policy.compose(circuitBreaker).and(retry), or use Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.TIMEOUT, PatternKind.RETRY, OrderingRule.Severity.WARN,
                    "Timeout wraps Retry: this ordering is valid for a per-attempt timeout, which is what the "
                            + "library implements today, but may be a mistake if an overall deadline across the "
                            + "whole retry loop was intended instead",
                    "If a per-attempt timeout was intended, prefer composing Retry before Timeout, "
                            + "e.g. Policy.compose(retry).and(timeout), or use Policy.useOptimumOrder(...). If an "
                            + "overall deadline was intended, configure Retry.withOverallDeadline(...) instead, "
                            + "which suppresses this warning",
                    Resilient::hasOwnDeadline),
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.CIRCUIT_BREAKER, OrderingRule.Severity.ERROR,
                    "Bulkhead wraps CircuitBreaker: a permit is reserved before the circuit state is known, "
                            + "wasting bulkhead capacity on a call that fails immediately once the circuit check "
                            + "runs — no legitimate use case",
                    "Compose CircuitBreaker before Bulkhead so the circuit is checked before a permit is "
                            + "reserved, e.g. Policy.compose(circuitBreaker).and(bulkhead), or use "
                            + "Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.BULKHEAD, PatternKind.RATE_LIMITER, OrderingRule.Severity.ERROR,
                    "Bulkhead wraps RateLimiter: a permit is reserved before the rate limit is checked, "
                            + "wasting bulkhead capacity on a call that gets rejected once the rate-limit check "
                            + "runs — no legitimate use case",
                    "Compose RateLimiter before Bulkhead so the rate limit is checked before a permit is "
                            + "reserved, e.g. Policy.compose(rateLimiter).and(bulkhead), or use "
                            + "Policy.useOptimumOrder(...)",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.RETRY, PatternKind.RATE_LIMITER, OrderingRule.Severity.WARN,
                    "Retry wraps RateLimiter: each attempt is independently subject to the rate limit instead "
                            + "of the whole call being gated once, outermost. Legitimate when the limiter exists "
                            + "to bound the rate of outbound calls per attempt. Note: Retry's default "
                            + "shouldRetry only matches IOException and UncheckedIOException — it will not retry a "
                            + "RateLimiterException unless shouldRetry is extended to cover it",
                    "If the limiter is meant to gate the whole call once, prefer composing RateLimiter before "
                            + "Retry, e.g. Policy.compose(rateLimiter).and(retry), or use "
                            + "Policy.useOptimumOrder(...). If this per-attempt ordering is intended, extend "
                            + "shouldRetry to also match RateLimiterException",
                    NEVER_SUPPRESS),
            new OrderingRule(PatternKind.RETRY, PatternKind.BULKHEAD, OrderingRule.Severity.WARN,
                    "Retry wraps Bulkhead: the permit is re-acquired per attempt instead of held for the whole "
                            + "retry loop. Legitimate when the intent is to avoid monopolizing a permit during "
                            + "backoff waits. Note: Retry's default shouldRetry only matches IOException and "
                            + "UncheckedIOException — it will not retry a BulkheadFullException unless shouldRetry "
                            + "is extended to cover it",
                    "If one permit should be held for the whole retry loop, prefer composing Bulkhead before "
                            + "Retry, e.g. Policy.compose(bulkhead).and(retry), or use Policy.useOptimumOrder(...). "
                            + "If this per-attempt ordering is intended, extend shouldRetry to also match "
                            + "BulkheadFullException",
                    NEVER_SUPPRESS));

    private final List<Resilient<T>> patterns;
    private final List<ResilienceEvent.Listener> listeners;

    private Policy(List<Resilient<T>> patterns, List<ResilienceEvent.Listener> listeners) {
        if (patterns.isEmpty()) {
            throw new InvalidPolicyException(
                    "Policy must have at least one pattern",
                    "Call Policy.compose(pattern) with at least one Resilient pattern");
        }
        this.patterns = List.copyOf(patterns);
        this.listeners = List.copyOf(listeners);
    }

    /**
     * Create a policy with a single pattern. This pattern becomes the outermost layer.
     */
    public static <T> Policy<T> compose(Resilient<T> pattern) {
        Objects.requireNonNull(pattern, "pattern must not be null");
        return new Policy<>(List.of(pattern), List.of());
    }

    /**
     * Add another pattern to this policy. The new pattern becomes the innermost layer,
     * closest to the operation; patterns added earlier stay further out.
     *
     * The new pattern is checked against every pattern already in the chain (transitively, not
     * just the adjacent one) for known-bad orderings: Retry wrapping CircuitBreaker is rejected
     * with {@link InvalidPolicyException}; Timeout wrapping Retry logs a WARN but proceeds, also
     * emitting a {@link PolicyValidationWarning} to any listener already attached via
     * {@link #withListener(ResilienceEvent.Listener)}.
     *
     * @throws InvalidPolicyException if the resulting ordering is known to be broken at runtime
     */
    public Policy<T> and(Resilient<T> pattern) {
        Objects.requireNonNull(pattern, PATTERN_MUST_NOT_BE_NULL);
        validateOrdering(pattern);
        var newPatterns = new ArrayList<>(patterns);
        newPatterns.add(pattern);
        return new Policy<>(newPatterns, listeners);
    }

    /**
     * Add a listener notified of every {@link PolicyValidationWarning} emitted by this instance.
     * Only observes warnings raised by {@link #and(Resilient)} calls made after this listener was
     * attached — {@link #useOptimumOrder(Resilient[])} builds its entire chain in one call with no
     * opportunity to attach a listener mid-build, so any warning it triggers is only visible via
     * the SLF4J log, which always fires regardless. Listener exceptions are logged and otherwise
     * ignored — a broken listener never affects the outcome.
     */
    public Policy<T> withListener(ResilienceEvent.Listener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        var newListeners = new ArrayList<>(listeners);
        newListeners.add(listener);
        return new Policy<>(patterns, newListeners);
    }

    /**
     * Create a policy from the given patterns, composed in the library's optimum
     * order regardless of the order they are passed in — outermost to innermost:
     * RateLimiter, CircuitBreaker, Bulkhead, Retry, Timeout.
     *
     * The result is a plain {@code Policy}, identical to what the equivalent
     * {@code compose(...).and(...)} chain produces, and goes through the same ordering guardrail.
     * The sort is stable: patterns of the same kind keep the relative order they were passed in.
     */
    @SafeVarargs
    public static <T> Policy<T> useOptimumOrder(Resilient<T>... patterns) {
        Objects.requireNonNull(patterns, PATTERN_MUST_NOT_BE_NULL);
        if (patterns.length == 0) {
            throw new InvalidPolicyException(
                    "Policy must have at least one pattern",
                    "Call Policy.useOptimumOrder(patterns) with at least one Resilient pattern");
        }
        var sorted = new ArrayList<Resilient<T>>(patterns.length);
        for (var pattern : patterns) {
            sorted.add(Objects.requireNonNull(pattern, PATTERN_MUST_NOT_BE_NULL));
        }
        sorted.sort(Comparator.comparingInt(pattern -> optimumOrderRank(pattern.patternKind())));

        var policy = compose(sorted.getFirst());
        for (var pattern : sorted.subList(1, sorted.size())) {
            policy = policy.and(pattern);
        }
        return policy;
    }

    /**
     * Position of each pattern kind in the optimum order; lower means further out.
     */
    private static int optimumOrderRank(PatternKind kind) {
        return switch (kind) {
            case RATE_LIMITER -> 0;
            case CIRCUIT_BREAKER -> 1;
            case BULKHEAD -> 2;
            case RETRY -> 3;
            case TIMEOUT -> 4;
            // CUSTOM patterns have unknown semantics, so they go innermost: every known
            // pattern's guarantee still applies around them, and sitting innermost they can
            // never form a known-bad (outer, inner) pair with the built-in kinds.
            case CUSTOM -> 5;
        };
    }

    /**
     * Check the pattern being added (the new innermost layer) against every pattern already in
     * the chain, applying each matching {@link OrderingRule}.
     *
     * If the outer chain or the new pattern is itself a {@code Policy}, it is recursively
     * flattened into the {@link PatternKind}s it actually contains, so a Retry nested inside a
     * sub-Policy (or a CircuitBreaker hidden inside one) is still visible to the transitive check
     * — nesting a Policy must not bypass the guardrail a flat chain would have hit.
     *
     * Each WARN-severity rule that fires (and isn't suppressed) also emits a
     * {@link PolicyValidationWarning} to the currently-registered listeners, in addition to,
     * not instead of, the SLF4J {@code WARN} log — the log always fires regardless of listeners.
     */
    private void validateOrdering(Resilient<T> newPattern) {
        Set<PatternKind> outerKinds = patterns.stream()
                .flatMap(outer -> flattenKinds(outer).stream())
                .collect(Collectors.toSet());
        var newKinds = flattenKinds(newPattern);

        for (var rule : ORDERING_RULES) {
            if (newKinds.contains(rule.inner()) && outerKinds.contains(rule.outer())) {
                if (rule.severity() == OrderingRule.Severity.ERROR) {
                    throw new InvalidPolicyException(rule.problem(), rule.suggestedFix());
                } else if (rule.severity() == OrderingRule.Severity.WARN && !rule.suppressWhen().test(newPattern)) {
                    log.warn("{}. {}.", rule.problem(), rule.suggestedFix());
                    emit(new PolicyValidationWarning(
                            Instant.now(), rule.outer(), rule.inner(), rule.problem(), rule.suggestedFix()));
                }
            }
        }
    }

    /** Listener exceptions are logged, not thrown: a bad listener must not affect the outcome. */
    private void emit(PolicyValidationWarning event) {
        for (var listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (Exception ex) {
                log.warn("Listener threw while handling {}", event, ex);
            }
        }
    }

    /**
     * The set of {@link PatternKind}s a pattern actually contributes to a chain: its own kind, or
     * — if it is itself a nested {@code Policy} — the flattened kinds of everything inside it.
     */
    private static <T> List<PatternKind> flattenKinds(Resilient<T> pattern) {
        if (pattern instanceof Policy<T> nested) {
            return nested.patterns.stream()
                    .flatMap(inner -> flattenKinds(inner).stream())
                    .toList();
        }
        return List.of(pattern.patternKind());
    }

    /**
     * True if any pattern in this chain has its own deadline, checked recursively through nested
     * {@code Policy} patterns. Without this override, a Retry configured with
     * {@code withOverallDeadline(...)} but nested inside a sub-{@code Policy} would report
     * {@code false} here (the {@link Resilient} default), silently defeating the Timeout-wraps-Retry
     * WARN suppression that the same Retry would get in a flat chain.
     */
    @Override
    public boolean hasOwnDeadline() {
        return patterns.stream().anyMatch(Resilient::hasOwnDeadline);
    }

    /**
     * Execute the operation through the pattern chain on the calling thread, blocking until complete.
     * Returns the result, or throws whichever exception the innermost failing pattern throws.
     * Policy propagates RuntimeExceptions (including all ResilientException subtypes) as-is, without wrapping.
     * An Error also propagates unchanged. A checked exception, which can only get here through a sneaky throw,
     * is wrapped in a ResilientException.
     *
     * @throws ResilientException if the operation fails after passing through the pattern chain
     */
    @Override
    public T call(Operation<T> operation) throws ResilientException {
        try {
            return buildChain(operation, 0).execute();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ResilientException("Policy execution failed", e);
        }
    }

    /**
     * Execute and capture an outcome (never throws).
     * Chains all patterns so each wraps the operation before execution.
     * Returns TimedOut when a timeout ended the call, also when a retry loop wrapped it. Any other
     * failure keeps the exception that {@link #call} would throw.
     */
    @Override
    public Outcome<T> outcome(Operation<T> operation) {
        try {
            return new Outcome.Success<>(buildChain(operation, 0).execute());
        } catch (Exception e) {
            return unwrapRetry(e) instanceof ResilientTimeoutException timeout
                    ? new Outcome.TimedOut<>(timeout.timeout())
                    : new Outcome.Failure<>(e);
        }
    }

    /** The failure that ended the retry loop or {@code thrown} itself if no retry loop wrapped it. */
    private static Throwable unwrapRetry(Throwable thrown) {
        var current = thrown;
        while (current instanceof RetryException retry) {
            current = retry.getCause();
        }
        return current;
    }

    /**
     * Build the chain recursively: each pattern wraps the next.
     * Pattern 0 (the first one composed) is outermost and executes first;
     * the last pattern added wraps the original operation directly.
     */
    private Operation<T> buildChain(Operation<T> innerOp, int patternIndex) {
        if (patternIndex == patterns.size()) {
            return innerOp;
        }

        var pattern = patterns.get(patternIndex);
        var nextOp = buildChain(innerOp, patternIndex + 1);

        return () -> pattern.call(nextOp);
    }
}

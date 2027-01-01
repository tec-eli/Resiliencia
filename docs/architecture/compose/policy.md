# Spec — Policy

Composes multiple patterns into a single execution chain. A Policy is itself a Resilient — it is interchangeable with
any single pattern anywhere a Resilient is expected.

```java
public final class Policy extends Resilient {
    public static Policy compose(Resilient outermost);
    public Policy and(Resilient inner);
    public static Policy useOptimumOrder(Resilient... patterns);
    public List<PolicyValidationWarning> warnings();
}
```

---

## Behavior

Patterns are declared in an explicit order, from outermost to innermost, wrapping the operation at the center:

```
Policy.compose(retry).and(circuitBreaker).and(timeout)

Retry → CircuitBreaker → Timeout → operation
```

`and` returns a new Policy and never changes the receiver. The patterns themselves are shared, so a CircuitBreaker used
in two policies keeps a single state.

Each pattern receives the next one as a `ComposedOperation`, so it can tell it apart from the operation of the user.

Each layer sees exactly what a caller of the layer inside it would see: a value, the operation's own exception, or a
library exception when the inner layer made the decision. Policy never wraps, unwraps or translates failures (see
"Failure contract" in `core.md`).

`patternName()` is `"policy"`. `patternKind()` stays `CUSTOM`, because a Policy is never one layer of a chain: only its
patterns are.

A nested Policy is flattened into the chain, so nesting never changes the behavior or hides an ordering problem.

`Policy` **never reorders a chain built by hand**.

### Recommended order

```
Retry → CircuitBreaker → RateLimiter → Timeout → Bulkhead → operation
```

- **Retry outermost** — each attempt goes through every other pattern, and nothing is held during the backoff.
- **CircuitBreaker inside Retry** — it measures each attempt, without the backoff. As it counts every retry, it opens
  sooner. Retry does not retry an open circuit by default, so no attempts are wasted.
- **RateLimiter inside CircuitBreaker** — every real call uses up quota, and calls rejected by an open circuit do not.
  With a `maxWait` above zero, the wait counts as call duration in the CircuitBreaker.
- **Timeout inside RateLimiter** — the limit applies to each attempt and does not include the wait for quota.
- **Bulkhead innermost** — the permit is released when the operation really ends, even if the Timeout has already
  expired. Waiting for a permit uses up the Timeout's limit; if it runs out during that wait and the
  operation never ran, the result is `BulkheadFullException`, not a timeout (see `timeout.md`).

Retrying a timeout still requires extending `shouldRetry`, since Retry does not retry `ResilientTimeoutException` by
default.

This order assumes **outgoing calls**. To limit incoming calls, put the RateLimiter outermost by hand.

`Policy.useOptimumOrder(...)` sorts the given patterns in this order and returns a regular Policy, subject to the same
validation. Patterns of the same kind keep their relative order. Custom patterns go innermost, because their behavior is
unknown.

Patterns of the same kind end up next to each other. For Timeouts this means that only the shorter one has any effect,
because both are inside the Retry, and it is reported as a warning. A limit for the whole retry loop is the
`overallDeadline` of the Retry.

It rejects a nested Policy with an `InvalidPolicyException` that says so: a Policy already has an order, which cannot be
mixed with this one without reordering it. Pass its patterns one by one, or use `compose`.

### Order validation

Each pattern added is checked against **every** pattern further out, not only the adjacent one, including those that
came from a nested Policy.

| Order (outer → inner)                              | Result  | Reason                                                                                                                      |
|----------------------------------------------------|---------|-----------------------------------------------------------------------------------------------------------------------------|
| Bulkhead → Timeout                                 | Error   | When the Timeout expires, the permit is released while the operation may still be running, which breaks the concurrency limit |
| Bulkhead → CircuitBreaker, Bulkhead → RateLimiter  | Warning | Calls that will be rejected use up a permit first                                                                           |
| Bulkhead → Retry                                   | Warning | The permit is held during the backoff, so a few failing calls can fill the Bulkhead without doing anything                  |
| Timeout → Retry without its own overall deadline   | Warning | The limit covers the whole retry loop, which can be cut off in the middle. Often a Timeout per attempt was intended         |
| Retry → Retry                                      | Warning | Attempts multiply: two retries of 3 attempts make up to 9 calls                                                             |
| Timeout → Timeout, with nothing between them       | Warning | Both measure the same, so only the shorter one has any effect                                                               |
| Retry → CircuitBreaker, RateLimiter or Bulkhead    | Allowed | It is the recommended order                                                                                                 |

An **error** throws `InvalidPolicyException`. It is reserved for a chain that breaks a pattern's guarantee. A
**warning** is for an order that is valid but often a mistake, and construction proceeds.

The same **instance** of a built-in pattern can't be twice in a chain, whatever is between them, and that is an error
too. Each call would go through its state twice:

- CircuitBreaker: a test call takes two permits. When only one is left, the inner layer rejects the call, the outer one
  counts that as a failure, and the circuit opens again although the service is healthy.
- Bulkhead: a call takes two permits. With a limit of 1, no call can ever run.
- RateLimiter: a call uses up twice the quota.
- Retry: the attempts multiply.
- Timeout: the inner one has no effect.

Two different instances of the same kind are allowed, because they are often needed: a limit per second and another per
hour, or a Bulkhead for the whole service and another for one client. A custom pattern can be repeated, because it may
have no state, such as one that only logs. The same instance can also be in several policies.

Two Timeouts with another pattern between them are not reported, because they measure different things: with a Retry, the
whole loop and each attempt, and with a RateLimiter, the wait for quota is only inside the outer one.

The Timeout → Retry warning is evaluated **for each Retry**. A Retry with an overall deadline does not trigger it, but
it does not silence it for another Retry in the chain.

Patterns are identified by `Resilient.patternKind()`, never with `instanceof` nor with `patternName()`.

### Warnings

Each warning is logged with SLF4J at `WARN` when the Policy is built, and kept in `warnings()`. The list is immutable
and covers the whole flattened chain, so the warnings of `useOptimumOrder` and of nested policies are not lost.

Policy has no event stream: its warnings are known once it is built, so there is nothing to subscribe to. Metrics read
them from `warnings()`.

`PolicyValidationWarning` is a final class with the `outer` and `inner` `PatternKind`, the `problem` and the
`suggestedFix`. It is not a `ResilienceEvent`.

---

## Configuration surface

A Policy only has its list of patterns, outermost first. With a single pattern it is valid. With none, `useOptimumOrder`
throws `InvalidPolicyException`.

The deadline of the whole retry loop is an option of Retry (`overallDeadline`), not of Policy, because it describes how
long Retry keeps trying.

---

## Failure

`InvalidPolicyException` is thrown when the Policy is built, never when it is called:

- the pattern list is empty,
- a Bulkhead wraps a Timeout, anywhere in the flattened chain,
- the same instance of a built-in pattern is twice in the flattened chain, or
- `useOptimumOrder` receives a nested Policy.

Its message has the problem and the suggested fix, in the same format as a warning, because it is often only seen in a
stack trace. `suggestedFix()` returns the second part alone. It extends `RuntimeException` directly.

At call time, Policy adds no exception of its own.

---

## Design rationale

**An explicit container.** `Policy` reads better than `retry.wrap(circuitBreaker.wrap(timeout))`, which reads inside
out, and it can be injected and inspected.

**Rejected order: RateLimiter → CircuitBreaker → Retry → Timeout → Bulkhead.** The CircuitBreaker measures the backoff,
so a retried call looks slow, and retries do not use up quota, so the real rate can exceed the limit.

**Why Retry → CircuitBreaker is no longer an error.** It was rejected because Retry would burn its attempts against an
open circuit. Retry does not retry `CircuitBreakerOpenException` unless `shouldRetry` covers it, so that does not
happen.

**Why not only warnings, or only errors.** Warnings alone would allow an order that breaks the Bulkhead's guarantee.
Errors alone would reject valid configurations.

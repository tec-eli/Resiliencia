# resiliencia-compose

`Policy` — explicit, user-ordered composition of resilience patterns into a single `Resilient`.

This module depends **only** on `resiliencia-core` (specifically `Resilient`), never on
`resiliencia-patterns`. Composition is structural: `Policy` wraps whatever `Resilient` instances it's
given, regardless of which module produced them.

## Scope

- `Policy` — immutable, fluent composition container; user defines wrap order explicitly.
- Order validation at construction time, checked transitively against every pattern already in the chain:
  - **An order that breaks a guarantee** → `InvalidPolicyException` thrown immediately (Bulkhead wrapping Timeout,
    or the same instance twice).
  - **A valid order that is often a mistake** → logged via SLF4J at `WARN` and kept in `warnings()`, and construction
    proceeds (Timeout wrapping a Retry without an overall deadline, Bulkhead wrapping CircuitBreaker, RateLimiter or
    Retry, Retry wrapping Retry, Timeout directly wrapping another Timeout).
- `useOptimumOrder(...)` — factory accepting patterns in any order, applies the recommended order internally
  (Retry → CircuitBreaker → RateLimiter → Timeout → Bulkhead, outermost to innermost) and the same validation. It does
  not accept a nested `Policy`, which already has an order.
- No global registry — every `Policy` instance is independent and explicitly constructed.

## Non-goals

- Does not implement any pattern itself (no Retry/Timeout/etc. logic) — see `resiliencia-patterns`.
- Does not depend on `resiliencia-patterns` — validation reasons about pattern *identity*
  (`PatternKind`), not concrete pattern classes.
- No metrics or framework wiring.

See `docs/architecture/compose/policy.md` for the full order-validation rule set and rationale.

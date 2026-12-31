# resiliencia-patterns

The five resilience patterns: Retry, Timeout, CircuitBreaker, Bulkhead, RateLimiter.

Each pattern is a standalone `Resilient` implementation, built on virtual threads, usable on its own or
composed via `resiliencia-compose`. This module depends on `resiliencia-core` and, for logging, `slf4j-api`.

## Scope

- `Retry` — retries failed operations up to a maximum number of attempts; deadline handling (hard stop:
  deadline re-checked immediately after sleep, before the next attempt is launched).
- `Timeout` — bounds execution via virtual thread cancellation.
- `CircuitBreaker` — rate-based thresholds (fractions, e.g. `0.5` = 50%), not count-based; sliding window
  state machine (Closed/Open/Half-Open).
- `Bulkhead` — concurrency limiting via permits.
- `RateLimiter` — window-based request throttling.
- One immutable configuration per pattern (e.g. `RetryConfig`), and one instance per name, created with
  `of(name, config)`, that holds the state. `Retry` and `CircuitBreaker` also have `of(name)`, with the defaults.
- Typed events per pattern (e.g. `RetryEvent`) for observability. `events().subscribe(...)` adds a listener, also while
  the pattern is in use.
- One unchecked exception per pattern that rejects calls, all extending `RejectedException`. A failure of the operation
  reaches the caller unchanged.

## Non-goals

- No composition/ordering logic (`Policy`, order validation) — see `resiliencia-compose`.
- No metrics aggregation or backend integration — see `resiliencia-metrics`.
- No framework-specific wiring (Spring/Quarkus/Micronaut annotations) — see the respective integration
  modules.
- No domain-specific behavior (e.g. LLM provider retry semantics) — belongs in consumer code.

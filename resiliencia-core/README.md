# resiliencia-core

Foundational contracts shared by every other module: `Resilient`, `Outcome<T>`, `ResilientException`, and the
`ResilienceEvent` SPI.

This module has **no dependencies** beyond the JDK (virtual threads baseline, Java 21+) and defines no
resilience behavior itself — no Retry, no CircuitBreaker, nothing pattern-specific lives here.

## Scope

- `Resilient` — the functional contract every pattern and `Policy` implement to expose `call()`,
  `callAsync()`, `outcome()`.
- `Outcome<T>` — sealed result type with three variants: `Success`, `Failure`, and `TimedOut`.
- `ResilientException` — sealed root of the exceptions that the library decides: a rejection, an expired deadline or a
  cancellation. A failure of the operation is never wrapped in it.
- `RejectedException` — base of the exceptions that mean that the operation never ran.
- `ResilientTimeoutException` and `CancelledException` — a deadline expired, or the thread was interrupted.
- `ResilienceEvent` — the SPI (marker interface + `Listener`) that patterns implement their typed event
  hierarchies against. No logging or metrics backend lives here — only the contract.
- `module-info.java` — no dependencies exported beyond `java.base`.

## Non-goals

- No pattern implementations (Retry, Timeout, etc.) — see `resiliencia-patterns`.
- No composition logic (`Policy`, order validation) — see `resiliencia-compose`.
- No metrics backend or logging implementation — see `resiliencia-metrics` and the framework integration modules.

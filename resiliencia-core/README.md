# resiliencia-core

Foundational contracts shared by every other module: `Resilient`, `Outcome<T>`, `ResilientException`, and the
`ResilienceEvent` SPI.

This module has **no dependencies** beyond the JDK (virtual threads baseline, Java 21+) and defines no
resilience behavior itself — no Retry, no CircuitBreaker, nothing pattern-specific lives here.

## Scope

- `Resilient` — the abstract class every pattern and `Policy` extend. They implement `call()`; `run()`,
  `callAsync()` and `outcome()` are final and built on it, so they always report the same failure.
- `Outcome<T>` — sealed result type with two variants, `Success` and `Failure`. A `Failure` carries exactly what `call()`
  would have thrown.
- `ResilientException` — sealed root of the exceptions that the library decides: a rejection, an expired deadline or a
  cancellation. A failure of the operation is never wrapped in it.
- `RejectedException` — base of the exceptions that mean that the operation never ran.
- `ResilientTimeoutException` and `CancelledException` — a deadline expired, or the thread was interrupted.
- `ResilienceEvent` and `EventStream` — the SPI that patterns implement their typed event hierarchies against, and
  the way to subscribe to them. No logging or metrics backend lives here — only the contract.
- `module-info.java` — no dependencies exported beyond `java.base`.

## Non-goals

- No pattern implementations (Retry, Timeout, etc.) — see `resiliencia-patterns`.
- No composition logic (`Policy`, order validation) — see `resiliencia-compose`.
- No metrics backend or logging implementation — see `resiliencia-metrics` and the framework integration modules.

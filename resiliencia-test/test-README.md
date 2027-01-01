# resiliencia-test

Test fakes and utilities for consumers writing tests against code that uses resiliencia — not the test
suite for resiliencia itself.

Depends on `resiliencia-core`, `resiliencia-patterns` and `resiliencia-metrics`.

## Scope

- `ManualClock` — a controllable time source consumers can inject to deterministically test time-dependent
  pattern behavior (deadlines, windows, backoff) without real sleeps.
- Fakes/stubs for `Resilient` and related contracts, letting consumers isolate their own code from real
  pattern behavior in unit tests.
- `CapturingListener` — a thread-safe listener that records every event it receives, in
  arrival order, for assertion in tests (e.g. verifying `events().subscribe(listener)`
  emits the expected events).
- `FakeMetricSink` — an in-memory `MetricSink`, to assert which metrics were recorded.
- Assertion helpers for common scenarios (e.g. asserting an operation was retried N times), where useful
  and genuinely reusable.

## Non-goals

- Not resiliencia's own internal test suite (unit tests live alongside each module; concurrency tests live
  in `resiliencia-stress`).
- No pattern or composition logic — this module only provides test doubles for them.

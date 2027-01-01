# resiliencia-metrics

Backend-neutral translation of the patterns and `Policy` into counters, timers and gauges. This module maps them once; it
does not ship a metrics backend itself.

Full design: `docs/architecture/metrics/metrics.md`.

Depends on `resiliencia-core`, `resiliencia-patterns`, **and** `resiliencia-compose`, because
`bind` takes the concrete patterns and `Policy`.

## Scope

- `MetricSink`: the interface each backend implements (`count`, `time`, `gauge`). It knows nothing about patterns.
- `ResilienceMetrics`: `bind(pattern)` subscribes to its events for counters and timers, and registers gauges that read
  the live value, until the `Subscription` it returns is closed. `bind(policy)` counts its `warnings()`.

## Non-goals

- No concrete backend integration (Micrometer, OpenTelemetry, Prometheus, etc.) — those are separate
  modules that depend on this one.
- No independent aggregation/windowing state — gauges read the values that the pattern already
  computes.
- Does not implement `Policy` or pattern logic — read-only observer of events produced elsewhere.
- Logging is minimal and internal-failure-only: `ResilienceMetrics` logs at WARN via SLF4J when a
  sink throws, so a broken backend never propagates into the protected call. This
  supersedes an earlier, informally-assumed direction toward `System.Logger` — see `ARCHITECTURE.md`'s
  "Logging" section for why SLF4J was chosen project-wide instead.

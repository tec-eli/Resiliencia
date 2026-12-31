# resiliencia-micrometer

Micrometer backend for `resiliencia-metrics`: an implementation of `MetricSink`.

Depends on `resiliencia-metrics`.

## Scope

- Records counts, durations and gauges as Micrometer `Counter`, `Timer` and `Gauge`. The names and tags come from
  `resiliencia-metrics`.
- `MicrometerMetricSink`: construct directly with your own `MeterRegistry` (framework
  autoconfiguration lives in the `resiliencia-spring`/`resiliencia-quarkus`/`resiliencia-micronaut`
  modules, not here — this module has no auto-binding helper of its own yet).

## Non-goals

- No metrics contract definitions — see `resiliencia-metrics`.
- No framework-specific autoconfiguration (Spring Boot starters, Quarkus extensions) — those modules
  depend on this one, not the other way around.
- No OpenTelemetry integration — see `resiliencia-opentelemetry`.

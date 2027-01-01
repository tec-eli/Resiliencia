# resiliencia-opentelemetry

OpenTelemetry backend for `resiliencia-metrics`: an implementation of `MetricSink`.

Depends on `resiliencia-metrics`.

## Scope

- Records counts, durations and gauges with OpenTelemetry instruments. The names and attributes come from
  `resiliencia-metrics`, so they are the same as with Micrometer.
- `OpenTelemetryMetricSink`: construct directly with a `Meter` obtained from your own
  `OpenTelemetry`/`SdkMeterProvider` instance (framework autoconfiguration lives in the integration
  modules, not here — this module has no wiring helper of its own yet).
- `DurationInstrumentationMode`: controls how duration metrics (`resilience.timeout.duration`,
  `resilience.circuitbreaker.calls`) are recorded — `SAFE` (default) or `DETAILED` (opt-in). Pass it
  as the second constructor argument; omitting it uses `SAFE`. Durations are in seconds in both.
  - `SAFE`: a lock-free counter pair — `<name>.count` and `<name>.sum` — instead of the base metric
    name. No percentile/distribution data; mean is derivable as `sum / count` at query time. Zero
    per-call pinning risk by construction.
  - `DETAILED`: a `DoubleHistogram` under the base metric name, giving full percentile/distribution
    data. Accepts a known risk: some histogram aggregations of the OpenTelemetry SDK synchronize on
    every recorded value, which can pin a virtual thread. The exponential one does, and so does the
    default one in older versions such as 1.63.0, but not in 1.69.1. Only opt in if you control the
    SDK version and the `View` configuration of the `MeterProvider`. See `DurationInstrumentationMode`'s
    Javadoc and `docs/architecture/metrics/metrics.md`'s "Backend audit" section for the full
    rationale. Needs `opentelemetry-api` 1.32 or later, which Spring Boot 3.3 and later include.

## Non-goals

- No metrics contract definitions — see `resiliencia-metrics`.
- No framework-specific auto-configuration — see `resiliencia-spring`/`resiliencia-quarkus`/
  `resiliencia-micronaut`.
- No Micrometer integration — see `resiliencia-micrometer`.
- No tracing/spans — this module covers metrics only; tracing is out of scope for v1.

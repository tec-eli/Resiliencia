# Spec — Metrics

Backend-neutral translation of patterns and Policy into counters, timers and gauges. The mapping from events to metrics
exists **once**, in `resiliencia-metrics`. A backend only implements `MetricSink`, which knows nothing about patterns.

```java
var metrics = new ResilienceMetrics(sink);
metrics.bind(circuitBreaker);
metrics.bind(retry);
```

---

## Dependency

`resiliencia-metrics` depends on `resiliencia-core`, `resiliencia-patterns` and `resiliencia-compose`, because `bind`
takes the concrete patterns and Policy. All three appear in its public API, so its `module-info` declares them `requires
transitive`. The same rule applies to the backend modules and the library whose types their constructors take.

---

## `MetricSink`

```java
public interface MetricSink {
    void count(String metric, Map<String, String> tags, long amount);
    void time(String metric, Map<String, String> tags, Duration elapsed);
    Subscription gauge(String metric, Map<String, String> tags, DoubleSupplier value);
}
```

- `count` adds `amount` to a counter. It is 1 for everything except `resilience.circuitbreaker.closed_test_calls`, which
  adds several test calls at once.
- `time` records a duration. How it is stored (timer, histogram or counter pair) is up to the backend.
- `gauge` registers a gauge. The backend calls `value` each time it reads the metric. Closing the `Subscription` removes
  it. One `ResilienceMetrics` never registers the same metric and tags again before closing the previous one. Two of them
  over the same backend can, and then closing one must not remove the gauge of the other. Micrometer keeps the gauge
  that was registered first.
- Reading a gauge can fail, for example with a faulty custom `Clock`. The other gauges must still be reported.

**Requirements for every implementation:**

- **Non-blocking.** No I/O and no lock that could wait.
- **Few allocations**, since `count` and `time` run on every call.
- **No `synchronized` in resiliencia's own code.** What the application's metrics library does is out of its control;
  see "Backend audit".

**Rejected alternative:** the previous typed contract, with sealed `Snapshot` and `Counters` records and a `switch` in
each backend. It was chosen before any backend existed, for its compile-time exhaustiveness. In practice, Micrometer and
OpenTelemetry repeated the same mapping of the same metrics, and storing gauge values from events left them stale.

---

## `ResilienceMetrics`

```java
public final class ResilienceMetrics {
    public ResilienceMetrics(MetricSink sink);
    public ResilienceMetrics(MetricSink sink, Set<Class<? extends Throwable>> causeAllowlist);
    public Subscription bind(Retry retry);
    public Subscription bind(Timeout timeout);
    public Subscription bind(CircuitBreaker circuitBreaker);
    public Subscription bind(Bulkhead bulkhead);
    public Subscription bind(RateLimiter rateLimiter);
    public Subscription bind(Policy policy);
}
```

`bind` subscribes to the pattern's events for counters and timers, and registers its gauges. It rejects `null`.

`bind(Policy)` only counts the entries of `warnings()`, once, so closing what it returns has no effect. It does **not**
bind the patterns inside the Policy, since a pattern shared by several policies would be counted more than once.

There is no no-op implementation: an application without metrics binds nothing.

### Counters and timers come from events, gauges read the live value

Counters and timers are recorded synchronously, on the thread that emits the event. It is in-memory work; exporting is
done by the metrics library on its own threads.

Gauges read the pattern when the backend asks: `state()` and `failureRate()` on CircuitBreaker, `activeCalls()` on
Bulkhead, `remainingPermits()` on RateLimiter. Therefore:

- they exist as soon as the pattern is bound, without waiting for a first event;
- events that arrive out of order cannot leave a wrong value behind;
- an idle RateLimiter reports its renewed permits without needing a call.

### A failing backend never affects a call

Each call to the sink is isolated. If it throws an `Exception` or a `LinkageError`, it is logged at `WARN` and ignored,
and when an event feeds two metrics, the second one is still recorded. A `LinkageError` is what Java throws when the
library of the backend is a version without a class or method the sink uses. Any other `Error`, such as
`OutOfMemoryError`, is about the whole application, so it is not hidden.

The log is not throttled: a backend that fails on every call is rare, and throttling would add state to a module meant
to stay minimal.

### Bind each instance once

Binding the same instance twice counts every event twice. The library does not detect it, in line with "No global
registry" in `ARCHITECTURE.md`.

### Closing a binding

A pattern is usually created once and reused, so most applications never close anything. It is needed when an instance
is replaced or no longer used: without it, the backend would keep reading the old instance and keep it in memory.

Closing the `Subscription` stops the counters and timers and removes the gauges. What was already counted stays in the
backend, which never lowers a counter.

Two instances of the same kind with the same name share each gauge, which shows the one **bound last** among those
still bound. The replacement can therefore be bound before or after closing the old one, and the gauge never points to
an instance that was closed. This is solved once here, before the sink, instead of in each backend.

**Rejected alternative:** an `unbind(pattern)` method. It would need a registry of bound instances, and it would be a
second way of doing what `events().subscribe(...)` already does with a `Subscription`.

---

## Metrics

Names follow `resilience.<pattern>.<metric>`. Both Micrometer and OpenTelemetry use dots natively, and translate them
when exporting to Prometheus. All metrics carry the `name` tag, except the Policy one.

| Pattern        | Source                                                 | Metric name                                   | Type    | Other tags                          |
|----------------|--------------------------------------------------------|-----------------------------------------------|---------|-------------------------------------|
| Retry          | `AttemptFailed`                                        | `resilience.retry.failed_attempts`            | counter | `cause` (opt-in)                    |
| Retry          | `Succeeded`                                            | `resilience.retry.succeeded`                  | counter | —                                   |
| Retry          | `Exhausted`                                            | `resilience.retry.exhausted`                  | counter | `cause` (opt-in)                    |
| Retry          | `NotRetryable`                                         | `resilience.retry.not_retryable`              | counter | `cause` (opt-in)                    |
| Retry          | `Interrupted`                                          | `resilience.retry.interrupted`                | counter | `cause` (opt-in)                    |
| Timeout        | `Succeeded`                                            | `resilience.timeout.duration`                 | timer   | —                                   |
| Timeout        | `Failed`                                               | `resilience.timeout.failed`                   | counter | `cause` (opt-in)                    |
| Timeout        | `TimedOut`                                             | `resilience.timeout.timed_out`                | counter | —                                   |
| Timeout        | `AbandonedWorkerSucceeded`, `AbandonedWorkerFailed`    | `resilience.timeout.abandoned`                | counter | `outcome`                           |
| CircuitBreaker | `state()`                                              | `resilience.circuitbreaker.state`             | gauge   | — (Closed 0, Open 1, HalfOpen 2)    |
| CircuitBreaker | `failureRate()`                                        | `resilience.circuitbreaker.failure_rate`      | gauge   | —                                   |
| CircuitBreaker | `Opened`, `HalfOpened`, `Closed`                       | `resilience.circuitbreaker.transitions`       | counter | `to`, `reason` (`NONE` if not OPEN) |
| CircuitBreaker | `Closed` (adds `successfulTestCalls`)                  | `resilience.circuitbreaker.closed_test_calls` | counter | —                                   |
| CircuitBreaker | `CallRecorded`                                         | `resilience.circuitbreaker.calls`             | timer   | `successful`                        |
| CircuitBreaker | `Rejected`                                             | `resilience.circuitbreaker.rejected`          | counter | `phase`                             |
| Bulkhead       | `activeCalls()`                                        | `resilience.bulkhead.active_calls`            | gauge   | —                                   |
| Bulkhead       | `Permitted`, `Rejected`                                | `resilience.bulkhead.calls`                   | counter | `outcome`                           |
| RateLimiter    | `remainingPermits()`                                   | `resilience.ratelimiter.remaining_permits`    | gauge   | —                                   |
| RateLimiter    | `Permitted`, `Rejected`                                | `resilience.ratelimiter.calls`                | counter | `outcome`                           |
| Policy         | `warnings()`                                           | `resilience.policy.validation_warnings`       | counter | `outer`, `inner` (no `name`)        |

`resilience.retry.failed_attempts` counts attempts and `resilience.retry.succeeded` counts calls, so they cannot be
combined directly into a success rate.

Every series of a metric has the same tags, with a fixed value such as `NONE` when one does not apply. Prometheus
requires it, and with Micrometer 1.16 and earlier the series that arrive with other tags are lost.

Events added in a later version have no metric until the mapping covers them. The mapping ignores unknown ones.

`resiliencia-metrics` never computes its own rates or windows; it reports what the pattern calculated. A different time
window is an aggregation for the metrics backend.

---

## Cardinality

Backends degrade badly when a tag has unbounded values, so the bounds are part of this module instead of depending on
each application's discipline.

- **Bounded by design:** `outcome`, `to`, `reason`, `phase`, `successful`, `outer` and `inner` come from small, closed
  sets.
- **`name`** must be a static text, never derived from a request or a tenant. Names are not checked for uniqueness: two
  patterns of the same kind with the same name share their counters, and their gauges show the one bound last.
- **`cause`** is off by default. It is enabled with `causeAllowlist`, and its value is the **full class name** of the
  most specific class in the list that matches the exception, or `other` if none does. There are never more than
  `allowlist.size() + 1` values, and two classes with the same simple name are not merged.
- **Never used as a tag:** exception messages, request or user IDs, URLs, stack traces or any other free text.

As a last resort for names that are not static, `ResilienceMetrics` limits the distinct combinations of metric and tags
it passes to the sink to 10,000. The limit covers counters, timers and gauges, and applies to every backend because it
sits before the sink. Once reached, combinations already known keep working, new ones are dropped, and a single `WARN`
is logged. Known ones are never evicted, since that would silently stop a metric in use. Only closing a binding makes
room, for its gauges. The limit is approximate under
concurrent registration, to avoid a lock.

**Rejected alternatives for `cause`:** an on/off flag, which does not limit the number of values; and a
`Function<Throwable, String>`, which would let messages or other free text through.

---

## Testing

`resiliencia-test` provides an in-memory `MetricSink` to assert what was recorded. Metrics tests use real patterns with
a `ManualClock`, since events cannot be built by hand.

---

## Backend audit — virtual-thread pinning scope

**Structural finding (confirmed, independent of exact library version):** neither
`resiliencia-micrometer` nor `resiliencia-opentelemetry` controls the concrete metrics
implementation at runtime. `resiliencia-opentelemetry` depends only on `opentelemetry-api`
(interfaces) — the actual aggregator/lock behavior is decided by whichever concrete
`MeterProvider` the consuming application wires in, not by resiliencia's code.
`resiliencia-micrometer` similarly calls `MeterRegistry.counter(...).increment()` against whatever
concrete `MeterRegistry` the app supplies (`SimpleMeterRegistry`, `PrometheusMeterRegistry`, etc.)
— resiliencia doesn't choose that either.

**Consequence:** a blanket guarantee that "`MetricSink` implementations must not pin
virtual threads" is not achievable end-to-end for OTel- or Micrometer-backed consumers, because
pinning can originate inside a concrete backend implementation resiliencia does not control. For
example, some `Histogram` aggregations of the OpenTelemetry Java SDK synchronize on every recorded
measurement, and which ones do depends on the SDK version (see "Verified findings" below) — if an
application wires in a `MeterProvider` backed by one of them, pinning risk exists regardless of
resiliencia's own code.

**Decision — scope the contract precisely, don't weaken it globally.** "Must not pin virtual
threads" applies strictly to code resiliencia itself writes (see "`MetricSink`" above).
It does not, and cannot, extend as a guarantee over the consuming application's chosen concrete
backend — documented as a known, non-eliminable limitation, not silently assumed away.

**What IS fully within resiliencia's control, from the same audit:** `resiliencia-micrometer` must
**not** enable `.publishPercentileHistogram()` or `.serviceLevelObjectives(...)` by default on any
`Timer` it creates. The histogram machinery backing those Micrometer features uses `synchronized`
internally (see "Verified findings" below) — a real, *avoidable* pinning risk, since resiliencia's
own code decides whether to opt a `Timer` into those features, unlike the structural backend-choice
issue above. **Note the asymmetry with OTel:** for Micrometer this is avoidable because
`publishPercentileHistogram()`/`serviceLevelObjectives()` are opt-in calls resiliencia's own
`Timer`-creation code simply never makes. For OTel, `resiliencia-opentelemetry` records durations
via `DoubleHistogram.record(...)` (see the table above — `resilience.timeout.duration`,
`resilience.circuitbreaker.calls`), and whether that synchronizes depends on the aggregation and on the
version of the OTel SDK (see below). Unlike the Micrometer case, resiliencia's own code has no equivalent
"don't opt in" lever here — the
aggregation strategy is chosen by the consuming application via SDK `View` configuration, not by
anything the `Histogram.record()` API surface exposes to the caller. This is a second, narrower
instance of the same structural finding above, not a new, independently-avoidable risk.

**Verified findings** (direct source read against the pinned versions, GitHub tags
`v1.17.0` of `micrometer-metrics/micrometer`, July 2026, and the published sources of
`opentelemetry-sdk-metrics` 1.69.1, January 2027):

*Micrometer 1.17.0 (`micrometer-core`):*

- `io.micrometer.core.instrument.cumulative.CumulativeCounter` — the plain `Counter` implementation
  backing `increment()` for cumulative-mode registries (e.g. `SimpleMeterRegistry`,
  `PrometheusMeterRegistry`) — holds a single `private final DoubleAdder value` field;
  `increment(double)` is `value.add(amount)`. No `synchronized`, no explicit locking. Confirmed
  lock-free as expected.
- `io.micrometer.core.instrument.cumulative.CumulativeTimer` — backs `Timer.record(...)` for the
  same registries — holds `LongAdder count`, `LongAdder total`, and a `TimeWindowMax max`. The
  record path adds to the two `LongAdder`s; no `synchronized` anywhere in the class. Confirmed
  lock-free as expected.
- `io.micrometer.core.instrument.distribution.AbstractTimeWindowHistogram` (the shared parent class
  actually backing `TimeWindowPercentileHistogram`, used when `.publishPercentileHistogram()` or
  `.serviceLevelObjectives(...)` is enabled on a `Timer`) genuinely contains two `synchronized (this)`
  blocks: one inside `rotate()` (bucket-ring rotation) and one inside `takeSnapshot()`
  (percentile/bucket-count snapshot assembly, invoked on scrape). This confirms the existing
  mitigation guidance. One nuance worth recording precisely: `rotate()` is called on *every*
  `recordLong`/`recordDouble`, but it first does a cheap non-synchronized timestamp check and
  returns immediately unless the configured rotation interval has actually elapsed, then guards
  entry into the synchronized section with a `compareAndSet` on an `AtomicIntegerFieldUpdater`. So
  the pinning window is periodic (once per rotation interval, e.g. once per ring-buffer bucket
  width), not incurred on every single recorded value — still a genuine, avoidable risk once
  percentile/SLO histograms are enabled, just less frequent in practice than "every call."

*OpenTelemetry 1.69.1 (`opentelemetry-sdk-metrics`, the module an application wires in behind the
`opentelemetry-api` interfaces `resiliencia-opentelemetry` depends on):*

- The shared base class across all aggregations is
  `io.opentelemetry.sdk.metrics.internal.aggregator.AggregatorHandle`, and it contains **zero**
  `synchronized` code itself; `recordLong`/`recordDouble` delegate to an abstract
  `doRecordLong`/`doRecordDouble` implemented per concrete aggregation.
- **Counter-equivalent** (`LongSumAggregator.Handle`, `DoubleSumAggregator.Handle`, backing
  `LongCounter`/`DoubleCounter`): `doRecordLong`/`doRecordDouble` is `current.add(value)` against a
  `LongAdder`/`DoubleAdder` field. No `synchronized`. Lock-free, confirmed.
- **Gauge-equivalent** (`DoubleLastValueAggregator.Handle`, backing `DoubleGauge`/observable
  gauges): a write to a `volatile` field. No `synchronized`. Lock-free, confirmed.
- **Histogram** (`DoubleExplicitBucketHistogramAggregator.Handle` — the SDK's **default**
  aggregation for any `Histogram` instrument absent an explicit `View` override — backing
  `DoubleHistogram`/`LongHistogram`, which is what `resiliencia-opentelemetry` uses for duration
  metrics): lock-free. Bucket counts and sum are `LongAdder`/`DoubleAdder` fields, and a recording
  that meets a collection in progress waits for it with `Thread.yield()`, which does not pin. In
  1.63.0, the version audited before, the same class synchronized on **every** recorded value. The
  application chooses the SDK version, so the risk remains with older ones.
- **Exponential histogram** (`DoubleBase2ExponentialHistogramAggregator.Handle`, the alternative
  aggregation, selectable via a `View`): still synchronizes on every recorded value. It declares
  `doRecordDouble` and
  `doAggregateThenMaybeResetDoubles` as `synchronized` methods.
- `io.opentelemetry.api.metrics.DefaultMeter` (the no-op implementation used when no SDK
  `MeterProvider` is configured, i.e. plain `opentelemetry-api` with nothing wired in) has trivial
  empty-body `add(...)` methods — confirms that with the API dependency alone (no SDK), there is no
  pinning risk at all; the risk only materializes once a consuming application adds an SDK whose
  histogram aggregation synchronizes.

**Confidence:** high for all bullets above — each is a direct read of the exact source file at the
exact version (1.17.0 / 1.69.1), not inference from general recollection or a different
version.

### Duration modes in `resiliencia-opentelemetry`

Unlike with Micrometer's percentile histograms, resiliencia cannot avoid the possible lock of an OpenTelemetry
histogram by not enabling an option. The OpenTelemetry sink therefore offers two modes for `time`:

- **`SAFE` (default)** — a lock-free pair of counters, `<name>.count` and `<name>.sum`. The mean can be calculated, but
  there are no percentiles. A dashboard built on the base name alone finds nothing in this mode.
- **`DETAILED` (opt-in)** — a `DoubleHistogram` with the base name. It provides the full distribution, with the pinning
  risk described above, which depends on the SDK version and the aggregation of the application.

Durations are in **seconds** in both modes, as the OpenTelemetry conventions recommend. The default bucket boundaries of
a histogram are meant for milliseconds, so `DETAILED` suggests its own, from 5 ms to 10 s. A `View` of the application
takes precedence over them. Micrometer chooses the unit of its timers for each registry.

Both modes are an internal choice of the sink: `time` gives it the name, the tags and the duration, which is all either
one needs.

The modes are a closed enum rather than a strategy supplied by the user, so the safe default is guaranteed by the API.

---

## Supported versions of the metrics libraries

The application decides which version of Micrometer or OpenTelemetry is used, often through a framework such as Spring
Boot, and it can be older than the one these modules are compiled with.

- **Micrometer 1.13 or later.** `resiliencia-micrometer` must not call methods added after that version. Its compiled
  tests run a second time with 1.13.0 in every build, because compiling with the old version would hide the problem.
- **OpenTelemetry 1.32 or later, only for `DETAILED`.** That version added the method that sets the buckets of the
  histogram. `SAFE` does not use it.

---

## Failure handling

Binding `null` throws `NullPointerException`. Apart from that, `resiliencia-metrics` never throws: a broken backend
degrades observability, never the call being observed.

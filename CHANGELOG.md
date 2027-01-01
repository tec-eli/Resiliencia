# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.0.0-beta.2] - 2026-12-31

### Added
- `RejectedException`, the base of `CircuitBreakerOpenException`, `BulkheadFullException` and
  `RateLimitExceededException`, so one `catch` covers every call that was rejected
- `MetricSink`, the interface to implement for another metrics backend, and `FakeMetricSink` to test your metrics
- `Policy.warnings()`, with the orders that are valid but often a mistake
- `CancelledException`, thrown when the thread is interrupted during a call
- `ComposedOperation`, which a pattern receives from a `Policy` instead of the operation when another pattern is inside
- `CircuitBreaker.failureRate()`, `Bulkhead.activeCalls()` and `RateLimiter.remainingPermits()`
- Spring Boot (early preview): a `@Retry("beanName")` annotation that applies a `Retry` bean to a method.
  `resiliencia-spring` is not published yet
- Usage examples for each pattern in `resiliencia-examples`

### Changed
- **Breaking:** if the operation fails, its exception now reaches the caller unchanged. `Retry` throws the failure of
  the last attempt that ran, so `RetryExhaustedException`, `RetryRejectedException` and `RetryInterruptedException` are
  gone, and checked exceptions are no longer wrapped in `ResilientException`
- **Breaking:** an operation can throw checked exceptions. `Operation<T, X>`, `call`, `callAsync` and `outcome` have a
  second type parameter for the exception, and `call` declares it
- **Breaking:** `ResilientException` is sealed: it covers only rejections, expired timeouts and cancellations. Extend
  `RejectedException` for the rejections of your own pattern
- **Breaking:** an interrupted call throws `CancelledException`, and does not run if the thread was
  already interrupted. `Retry` does not retry it and `CircuitBreaker` does not record it, also when the operation throws
  `InterruptedException`
- **Breaking:** `Outcome.TimedOut` is gone. An expired timeout is a `Failure` with its `ResilientTimeoutException`:
  `case Outcome.Failure<String>(ResilientTimeoutException e)`
- **Breaking:** `Resilient` is now an abstract class. Your own pattern extends it and only implements `call`;
  `outcome` and `callAsync` are final and always report the same failure as `call`
- **Breaking:** a `null` operation always throws `NullPointerException`, also from `outcome`, and before the pattern
  counts or records anything. Before, it could open a circuit
- **Breaking:** `Policy.useOptimumOrder` has a new order, for outgoing calls: `Retry`, `CircuitBreaker`,
  `RateLimiter`, `Timeout`, `Bulkhead`. Each retry is now counted by the `CircuitBreaker` and uses up quota. It no
  longer accepts a `Policy`, which already has an order
- **Breaking:** `Policy` rejects `Bulkhead` around `Timeout`, because an expired timeout releases the permit while the
  operation may still be running. `Retry` around `CircuitBreaker` is now valid, and `Bulkhead` around
  `CircuitBreaker` or `RateLimiter` is only a warning
- **Breaking:** if a `Timeout` expires while the call still waits for its first permit, the caller gets
  `BulkheadFullException` or `RateLimitExceededException` instead of `ResilientTimeoutException`, and the operation
  never runs. A `CircuitBreaker` in the chain no longer counts it as a failure. If an earlier attempt ran, it is still a
  timeout. This needs a `Policy`: for patterns nested by hand, it is always a timeout
- **Breaking:** a `Timeout` with `cancelOnTimeout` set to `false` also ends a wait for a permit, and a `Retry` inside it
  starts no more attempts once it expires
- **Breaking:** `Policy.withListener` is gone: read `warnings()` instead. `PolicyValidationWarning` is a final class
  and no longer an event
- **Breaking:** metrics are connected with `new ResilienceMetrics(sink).bind(pattern)`, where the sink is a
  `MicrometerMetricSink` or an `OpenTelemetryMetricSink`. They replace `ResilienceMetricsListener`,
  `MicrometerResilienceMetrics`, `OpenTelemetryResilienceMetrics`, `NoOpMetrics`, `Snapshot` and `Counters`. The names
  of the metrics are the same
- **Breaking:** the `cause` tag of the metrics has the full class name, such as `java.io.IOException`, so two exceptions
  with the same simple name are no longer counted together. Update the dashboards and alerts that filter by it
- **Breaking:** `OutcomeAssert.failureCause()` returns `AbstractThrowableAssert<?, ? extends Throwable>`, so you can
  chain assertions without naming a type
- **Breaking:** `FakeResilienceMetrics` is replaced by `FakeMetricSink`
- **Breaking:** `ResilienceEvent.Listener` is gone: a listener is a `Consumer`. `CapturingListener` is one too, so you
  can pass it to `subscribe` directly
- **Breaking:** events are now final classes that only the library creates, instead of records, so new fields and new
  events can be added without breaking your code. Add a `default` branch to a `switch` over them
- **Breaking:** `CircuitState.Closed`, `Open` and `HalfOpen` are now final classes that only the library creates,
  instead of records. Read their data with the same methods as before, and compare states by type
- **Breaking:** the methods of the events have the same names in every pattern: `failure()` for the exception,
  `attempt()` for the number of attempts and `elapsed()` for the duration. `RetryEvent.Success` is now `Succeeded`, and
  the `CircuitBreaker` events have `successful()`, `failureRate()` and `successfulTestCalls()`
- **Breaking:** a circuit that reopens from HalfOpen reports the reason `TEST_CALL_FAILED` or `HALF_OPEN_TIMEOUT`,
  instead of `FAILURE_RATE_EXCEEDED`. The `reason` tag of `resilience.circuitbreaker.transitions` changes too
- **Breaking:** `ResilienceEvent` has a `name()` method, which your own events need to implement
- **Breaking:** the options of each pattern moved to an immutable `RetryConfig`, `TimeoutConfig`,
  `CircuitBreakerConfig`, `BulkheadConfig` or `RateLimiterConfig`, and you create the pattern with
  `of(name, config)`: `Bulkhead.of("db", BulkheadConfig.of(10).withMaxWait(maxWait))`. A pattern no longer has `withX`
  methods, which silently returned a copy with its own state. The configured values are read from `config()`
- **Breaking:** `RateLimiterException` is now `RateLimitExceededException`
- **Breaking:** `InvalidPolicyException` no longer extends `ResilientException`, because it reports a mistake in the
  code and not the result of a call. It extends `RuntimeException`
- **Breaking:** `Retry.create(name)` is now `Retry.of(name)`, like the other patterns
- **Breaking:** `withListener` is replaced in the patterns by `events().subscribe(listener)`, which can be called while
  the pattern is in use. Closing the returned `Subscription` stops the delivery
- **Breaking:** `RetryConfig.withInitialDelay`, `withMaxDelay`, `withOverallDeadline` and `Clock.sleep` take a
  `Duration` instead of milliseconds
- **Breaking:** `Retry` and `Timeout` are now final classes instead of records, so options can be added without
  breaking your code
- **Breaking:** the result type now belongs to each call instead of the pattern, so one `CircuitBreaker`, `Bulkhead` or
  `RateLimiter` can protect calls that return different types
- **Breaking:** `CircuitBreakerConfig.withRecordOnResult` also takes the result type:
  `withRecordOnResult(Response.class, r -> r.status() >= 500)`. Results of other types and `null` are not tested, and
  count as successful. `recordOnResult()` returns an `Optional`, empty if no predicate is set
- `resiliencia-test` no longer brings JUnit to your project. If you relied on that, declare your own JUnit dependency
- **Breaking for custom clocks:** the `Clock` SPI has a new `nanoTime()` method, used to measure elapsed time.
  If you implement `Clock` yourself, you need to add it
- **Breaking for tests:** `ManualClock.sleep` now behaves like `Thread.sleep`: it rejects a negative duration and
  throws `InterruptedException`, so code that calls it directly must handle that exception
- `CircuitBreaker` now rejects a null or negative `waitDurationInOpenState` or `slowCallDurationThreshold`

### Fixed
- `Retry`:
  - By default, it now retries `UncheckedIOException` as well as `IOException`
  - Jitter keeps spreading out the waits once the delay reaches `maxDelay`. Before, half of them were exactly
    `maxDelay`, so clients that failed together retried together
  - It no longer waits for a next attempt that could not start before the overall deadline
  - A very large overall deadline no longer makes `outcome()` throw
  - A `NaN` backoff multiplier or jitter factor is now rejected
- `CircuitBreaker`:
  - It no longer counts `BulkheadFullException`, `RateLimitExceededException` or the `RejectedException` of your own
    pattern as failures, even when `withRecordOn` covers them, so a local traffic spike cannot open the circuit. An open
    circuit inside another one still counts
  - It no longer stays HalfOpen forever when a test call never returns. It now reopens 60 seconds after the last permit
    was issued, configurable with `CircuitBreakerConfig.withMaxWaitDurationInHalfOpenState`
  - It now reopens from HalfOpen if the test calls succeed but their slow-call rate reaches `slowCallRateThreshold`.
    Before, a circuit opened by slow calls closed again while the downstream was still slow
  - It no longer counts calls cancelled by the caller as failures. Calls interrupted by an outer `Timeout` still count,
    unless they were waiting for their first permit
  - With `recordOn` set, a call interrupted by an outer `Timeout` is no longer counted as successful, which could close
    the circuit in front of a hung service
  - `ignoreOn` and `recordOn` now apply when the breaker wraps a `Retry`
  - Exceptions listed in `ignoreOn` are no longer counted as successful calls
  - A failure recorded right after the circuit closes is no longer lost
  - A slow call that finishes after the circuit has changed state no longer closes or reopens it
  - A listener or `recordOnResult` predicate that throws an `Error` no longer records a call twice or leaves the
    circuit stuck in HalfOpen
  - A `NaN` rate threshold is now rejected
- `Timeout`:
  - It logs an `Error`, such as `OutOfMemoryError`, that the operation throws after the limit has passed or after the
    caller was cancelled. Before, it was lost unless you subscribed to the events
  - It no longer drops the abandoned-worker event when the operation finishes right at the limit
- `Bulkhead`:
  - A listener that throws no longer leaks a permit
  - A `maxWait` shorter than one millisecond is now respected
- `RateLimiter`:
  - It no longer rejects callers that could still get a permit in the next window
  - A `maxWait` shorter than one millisecond is now respected
- Metrics:
  - Gauges now exist as soon as a pattern is bound and always report its current value
  - The limit of 10,000 combinations of metric and tags now covers counters and timers too, so pattern names that are
    not static cannot exhaust the memory of the metrics backend
- `ManualClock` no longer fails when it advances by a duration too long to represent
- Changing the system clock (for example, an NTP adjustment) no longer distorts timeouts, waits or measured durations
- Module path users no longer need to add `requires` for modules that appear in another module's public API
- `resiliencia-micronaut` now uses Micronaut 4.10.38, because Micronaut 5 requires Java 25.
  `resiliencia-micronaut` is not published yet

### Security
- Updated `opentelemetry-api` from 1.63.0 to 1.67.0 ([GHSA-ccrj-gw8r-854m](https://osv.dev/GHSA-ccrj-gw8r-854m)).
  This affects you if you use `resiliencia-opentelemetry`

## [1.0.0-beta.1] - 2026-08-23

### Added
- Five resilience patterns: Retry, Circuit Breaker, Timeout, Bulkhead, and Rate Limiter, built on virtual threads
- `Policy`: fluent composition of multiple patterns into a single, explicitly ordered execution chain
- Pattern ordering validation, rejecting unsafe compositions (e.g. Retry wrapping CircuitBreaker) at construction time
- Async execution support with cancellation via virtual thread interruption
- Result-based error handling with `outcome()` method (no exceptions required)
- Vendor-neutral metrics abstraction (`resiliencia-metrics`) with Micrometer and OpenTelemetry backends
- Test utilities for consumers: `ManualClock`, `FakeResilient`, `ResilienciaAssertions`
- Multi-module architecture with `module-info.java` boundaries on every module


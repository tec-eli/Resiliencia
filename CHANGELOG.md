# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.0.0-beta.2] - 2027-01-01

This version settles the public API before 1.0 and fixes several cases where a circuit opened, closed or got stuck for
the wrong reason.

**It has many breaking changes.** The
[migration guide](https://tec-eli.github.io/Resiliencia/docs/migration/beta-1-to-beta-2) explains how to update from
beta.1, with examples.

### Added
- One pattern instance can protect calls that return different types, such as a single `CircuitBreaker` for a whole
  service
- Operations can throw checked exceptions, and `call` declares them
- `run`, for operations that return nothing: `retry.run(() -> mail.send(message))`
- `RejectedException`, to handle every rejection with one `catch`, and `CancelledException`, for interrupted calls
- Listeners can be added and removed while a pattern is in use, with `events().subscribe(listener)`
- `CircuitBreaker.failureRate()`, `Bulkhead.activeCalls()` and `RateLimiter.remainingPermits()`, to read the current
  values
- `Policy.warnings()`, with the orders that are valid but often a mistake
- `MetricSink`, a small interface to send the metrics to another backend, and `FakeMetricSink`, to test them
- `Outcome.fold` and `withShouldRetry` accept more general functions, such as a `Predicate<Object>`
- `ComposedOperation`, which tells your own pattern whether it runs another pattern or the operation itself

### Changed

Everything in this section can break code written for beta.1.

**Calls and failures**
- The exception of the operation reaches you unchanged. `RetryExhaustedException`, `RetryRejectedException` and
  `RetryInterruptedException` are gone, and checked exceptions are no longer wrapped in `ResilientException`
- `ResilientException` covers only what the library decides: rejections, expired timeouts and cancellations. It is
  sealed, so extend `RejectedException` for the rejections of your own pattern
- `Outcome.TimedOut` is gone. An expired timeout is a `Failure` with a `ResilientTimeoutException`
- `ResilientTimeoutException` has the `name()` of the `Timeout` that expired, which its constructor takes first
- An interrupted call throws `CancelledException` and is never retried. If the thread was already interrupted, the
  operation never runs
- A `null` operation always throws `NullPointerException`, and never counts as a failed call
- `RateLimiterException` is now `RateLimitExceededException`, and its `estimatedWait()` tells how long until the next
  window. Its constructor takes it last
- `openSince()` of `CircuitBreakerOpenException` is now `openedAt()`, as in `CircuitState.Open`
- `InvalidPolicyException` extends `RuntimeException`, because it reports a mistake in the code. Its message also has the
  suggested fix

**Creating patterns**
- The options moved to an immutable configuration: `Bulkhead.of("db", BulkheadConfig.of(10).withMaxWait(maxWait))`
- The patterns and `Policy` have no type parameter. `withRecordOnResult` takes the result type instead
- `Retry.create` is now `Retry.of`, and its delays and deadline are a `Duration` instead of milliseconds
- `jitterFactor()` of `Retry` is now `jitter()`, like `withJitter`
- `withRecordOn` and `withIgnoreOn` only take `Exception` types, because an `Error` was never matched against them: it
  always counts as a failure
- The predicate of `withShouldRetry` receives an `Exception` instead of a `Throwable`, because an `Error` was never
  retried
- `CircuitBreaker` rejects a null or negative `waitDurationInOpenState` or `slowCallDurationThreshold`

**Policy**
- `useOptimumOrder` builds `Retry`, `CircuitBreaker`, `RateLimiter`, `Timeout`, `Bulkhead`, from the outside in. The
  circuit counts every attempt, and each attempt uses up rate limit. It no longer accepts another `Policy`
- `Bulkhead` around `Timeout` is rejected, because more calls than the limit could run at once
- The same instance can't be twice in a `Policy`. Each call took two permits from it, and a `CircuitBreaker` might
  never close again. Two instances of the same pattern are still valid
- `Retry` around `CircuitBreaker` is valid, and `Bulkhead` around `CircuitBreaker` or `RateLimiter` is only a warning
- `Bulkhead` around `Retry` is a warning, because the call keeps its permit while it waits to retry
- A `Timeout` directly around another `Timeout` is a warning, because only the shorter one has any effect
- If a `Timeout` expires while the call still waits for its first permit, you get the rejection of the `Bulkhead` or
  `RateLimiter`, and the operation never runs
- A `Timeout` that does not cancel the operation still ends a wait for a permit, and starts no more retries
- `Policy.patternName()` is `policy` instead of `custom`

**Events**
- `events().subscribe(listener)` replaces `withListener`, and a listener is a `Consumer`
- The same data has the same name in every event: `failure()`, `attempt()` and `elapsed()`. `RetryEvent.Success` is now
  `Succeeded`
- `RetryEvent.Rejected` is now `NotRetryable`. In the other patterns, `Rejected` means that the operation never ran
- The events and the circuit states are classes instead of records, so they can grow without breaking your code
- `successes()` of `CircuitState.HalfOpen` is now `successfulTestCalls()`, as in the `Closed` event
- A circuit that reopens from HalfOpen reports why: `TEST_CALL_FAILED` or `HALF_OPEN_TIMEOUT`

**Metrics**
- `new ResilienceMetrics(sink).bind(pattern)` connects a pattern, with a `MicrometerMetricSink` or an
  `OpenTelemetryMetricSink`
- `resilience.retry.attempts` is now `resilience.retry.failed_attempts`, which is what it always counted,
  `resilience.retry.rejected` is now `resilience.retry.not_retryable`, and `resilience.retry.success` is now
  `resilience.retry.succeeded`. The other names are the same
- `bind` returns a `Subscription`. Close it to disconnect a pattern that you replace or stop using
- OpenTelemetry durations are in seconds instead of milliseconds, with the same names. Update your alerts
- `DurationInstrumentationMode.DETAILED` needs OpenTelemetry 1.32 or later
- The `successful` tag of `resilience.circuitbreaker.calls` is now `outcome`, like in the other metrics. Its values are
  `SUCCEEDED` and `FAILED` instead of `true` and `false`
- The `cause` tag has the full class name, such as `java.io.IOException`
- Every `resilience.circuitbreaker.transitions` has a `reason` tag, which is `NONE` for `HALF_OPEN` and `CLOSED`

**Extending and testing**
- `Resilient` is an abstract class. Your own pattern only implements `call`
- `Clock` has a new `nanoTime()` method, and `sleep` takes a `Duration`
- Your own events need a `name()` method
- `FakeMetricSink` replaces `FakeResilienceMetrics`, and `ManualClock.sleep` can throw `InterruptedException`
- `OutcomeAssert.failureCause()` returns a type you can chain assertions on
- `resiliencia-test` no longer brings JUnit to your project

### Fixed

**CircuitBreaker**
- A full `Bulkhead`, an exceeded rate limit or a call cancelled by the caller no longer opens the circuit
- A test call that never returns no longer leaves the circuit HalfOpen forever. It reopens after 60 seconds, or the time
  set with `withMaxWaitDurationInHalfOpenState`
- A circuit opened by slow calls no longer closes while the service is still slow
- A call that started before the circuit changed state no longer closes or reopens it
- A failure recorded right after the circuit closes is no longer lost
- `recordOn` and `ignoreOn` work when the circuit wraps a `Retry`
- Exceptions in `ignoreOn` no longer count as successful calls
- With `recordOn` set, a call cut off by a `Timeout` no longer counts as successful, whether the `Timeout` is inside or
  outside the circuit. Neither does a call rejected by an open circuit inside this one
- A `recordOnResult` predicate that throws a `Throwable` that is neither an `Exception` nor an `Error` no longer leaves the
  circuit stuck in HalfOpen
- An `Error` thrown by a listener no longer records a call twice or leaves the circuit stuck in HalfOpen
- A large `slidingWindowSize` no longer makes every call slower

**Retry**
- `UncheckedIOException` is retried by default, like `IOException`
- Jitter keeps spreading out the waits once they reach `maxDelay`. Before, half of them were exactly `maxDelay`
- It no longer waits for an attempt that could not start before the overall deadline
- A very long overall deadline no longer makes `outcome` throw
- An `Error` of the operation is reported in the events and the metrics, so the call is no longer missing from them

**Timeout, Bulkhead and RateLimiter**
- `Timeout` logs an `Error` that the operation throws after the limit, which used to be lost
- `Timeout` no longer loses the event of an operation that finishes right at the limit
- `Bulkhead` no longer loses a permit when a listener throws an `Error`
- `RateLimiter` no longer rejects calls that could still get a permit in the next window
- A `maxWait` shorter than a millisecond is respected

**Metrics and tests**
- Micrometer 1.13, 1.14 and 1.15 work, which are the versions of Spring Boot 3.3, 3.4 and 3.5. Before, the calls of a
  pattern connected to the metrics failed with `NoSuchMethodError`
- Prometheus no longer loses the transitions of a circuit to `HALF_OPEN` and `CLOSED` with Micrometer 1.16 and earlier
- A version of the metrics library that lacks a class or a method no longer breaks the calls. It is logged instead
- Gauges exist as soon as a pattern is bound, and always have its current value
- With OpenTelemetry, a gauge that fails no longer hides the ones of other patterns
- Two `ResilienceMetrics` can share a Micrometer registry. Closing one does not remove the gauges of the other
- Pattern names that are not static can no longer exhaust the memory of the metrics backend: after 10,000 combinations
  of metric and tags, new ones are dropped
- `ManualClock` no longer fails when it advances by a very long duration

**Every module**
- When a listener fails, the log no longer has the exception message of your operation, which could contain personal data
- The jars include the license
- An operation that throws a `Throwable` that is neither an `Exception` nor an `Error`, which Kotlin or Scala can do, no
  longer leaves a `callAsync` future waiting forever
- Changes to the system clock no longer distort timeouts, waits or measured durations
- `NaN` is rejected as a rate threshold, backoff multiplier or jitter factor
- Module path users no longer need to add `requires` for modules that appear in the public API of another one

### Security
- Updated `opentelemetry-api` from 1.63.0 to 1.69.1, which fixes
  [GHSA-ccrj-gw8r-854m](https://osv.dev/GHSA-ccrj-gw8r-854m). This affects you if you use `resiliencia-opentelemetry`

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


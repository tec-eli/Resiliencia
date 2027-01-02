# Spec — Retry

Retries a failed operation a configurable number of times with optional waiting between attempts.

```java
var retry = Retry.of("payment-retry", RetryConfig.defaults()
    .withMaxAttempts(5)
    .withInitialDelay(Duration.ofMillis(100)));
```

---

## Behavior

When an attempt fails, Retry decides in this order:

1. If the call was cancelled, it stops with `CancelledException`. A cancelled call is never retried, whatever
   `shouldRetry` says.
2. If `shouldRetry` returns false for the exception, it stops. This is checked even on the last attempt.
3. If no attempts are left, or the overall deadline has passed or would pass during the backoff, it stops.
4. Otherwise it waits and tries again.

If any attempt succeeds, the caller gets its value. If Retry stops in step 2 or 3, the caller gets **the last attempt's
exception, unchanged**, except when a rejection ends the loop (see below). Adding a Retry around an operation therefore
never breaks an existing `catch` block. Whether Retry gave up or never retried, and after how many attempts, is only
reported in its events.

A `shouldRetry` that throws an exception is logged and treated as returning false.

### Rejected after a real attempt

A `RejectedException` tells the caller that the operation never ran. If the last attempt was rejected but an earlier one
ran, Retry throws **the failure of the last attempt that ran**. For example, attempt 1 fails with an `IOException` and
attempt 2 finds the circuit open: the caller gets the `IOException`.

If every attempt was rejected, the last rejection is thrown.

This also applies when `shouldRetry` covers rejections and the attempts run out. The event that ends the loop,
`NotRetryable` or `Exhausted`, keeps the rejection as its `failure`, so the reason it stopped is not lost.

### What is retried by default

Only `IOException` and `UncheckedIOException`, and their subclasses, which are assumed to be transient. Anything else is
assumed to be permanent, since retrying a bug only delays the report. The cause chain is not inspected.

The predicate receives an `Exception`, and not a `Throwable`, because an `Error` is never retried: it means that the JVM
or the code is broken, and another attempt would not help. It is still reported with `AttemptFailed` and `NotRetryable`,
so that the metrics count the call.

`withShouldRetry` replaces the default entirely, so a custom predicate must still match I/O failures if they should be
retried.

**Other patterns' exceptions are not retried by default.** A Retry around a Timeout, CircuitBreaker, Bulkhead or
RateLimiter only retries `ResilientTimeoutException`, `CircuitBreakerOpenException`, `BulkheadFullException` or
`RateLimitExceededException` if `shouldRetry` covers it:

```java
var config = RetryConfig.defaults().withShouldRetry(e ->
    e instanceof IOException || e instanceof ResilientTimeoutException);
```

This is also why a Retry around a CircuitBreaker does not burn its attempts against an open circuit.

### Backoff

The base delay starts at `initialDelay` and is multiplied by `backoffMultiplier` after each attempt, up to `maxDelay`.
Jitter is applied after that cap, so that clients that failed together do not retry together. The wait is drawn
uniformly between:

- `base * (1 - jitter)`, and
- the lower of `base * (1 + jitter)` and `maxDelay`.

`maxDelay` is therefore a hard limit. Once the base reaches it, jitter only shortens the wait, so waits keep spreading
out instead of all being exactly `maxDelay`.

An initial delay above `maxDelay` is capped, not rejected.

### Overall deadline

`overallDeadline` limits the total time spent on attempts and waits, measured from the first attempt. It is checked
**between** attempts and never interrupts one in progress; that is the job of a Timeout inside the Retry. A wait that
would reach the deadline is skipped, because no attempt could follow it.

Reaching the deadline counts as running out of attempts: the event is `Exhausted`.

If a Timeout **outside** the Retry expires, no further attempt starts, even with `cancelOnTimeout` set to false. It also
counts as running out of attempts.

With a deadline configured, `hasOwnDeadline()` returns true and Policy does not warn about a Timeout around this Retry.

### Cancellation

If the thread is interrupted during an attempt or a backoff, the loop stops at once and `CancelledException` is thrown
with the last failure as its cause.

---

## Configuration surface

`RetryConfig.defaults()`, refined with `withX` methods:

| Property            | Description                                                                 | Default                                 |
|---------------------|-----------------------------------------------------------------------------|-----------------------------------------|
| `maxAttempts`       | Total attempts, including the first. Must be >= 1                           | 3                                       |
| `initialDelay`      | Wait before the first retry. Must be >= 0                                   | 100 ms                                  |
| `backoffMultiplier` | Factor applied to the delay after each attempt. Must be >= 1.0              | 2.0                                     |
| `maxDelay`          | Hard limit for every wait. Must be >= 0                                     | unlimited                               |
| `jitter`            | Random spread of each wait, set with `withJitter`. Must be in [0.0, 1.0]    | 0.0 (off)                               |
| `overallDeadline`   | Total time for all attempts and waits. Must be >= 0                         | none                                    |
| `shouldRetry`       | Predicate that decides whether an exception is retried                      | `IOException`, `UncheckedIOException`   |
| `clock`             | Time source, for example a manual clock in tests                            | system clock                            |

The instance is created with `Retry.of(name)` or `Retry.of(name, config)`, and exposes `name()`, `config()` and
`events()`.

---

## Events

Every `RetryEvent` carries the timestamp and `name()`.

| Event           | When                                                        | Also carries           |
|-----------------|-------------------------------------------------------------|------------------------|
| `AttemptFailed` | An attempt failed                                           | `attempt`, `failure`   |
| `Succeeded`     | The call succeeded                                          | `attempt`              |
| `Exhausted`     | No attempts left, or a deadline was reached                 | `attempt`, `failure`   |
| `NotRetryable`  | `shouldRetry` declined the exception, or it was an `Error`  | `attempt`, `failure`   |
| `Interrupted`   | The call was cancelled during an attempt or a backoff       | `attempt`, `failure`   |

`attempt()` is the number of the attempt the event refers to, starting at 1. In every event but `AttemptFailed` it is
also the total number of attempts made.

A call whose thread was already interrupted makes no attempt and emits nothing.

The event is not called `Rejected`, because in the other patterns that means that the operation never ran.

---

## Failure

Retry has no exception of its own. It throws the last attempt's exception, the failure of the last attempt that
ran if a rejection ended the loop, or `CancelledException`.

**Rejected alternative:** `RetryExhaustedException`, `RetryRejectedException` and `RetryInterruptedException`. They
wrapped every failure, even one that was never retried, and forced Policy and CircuitBreaker to unwrap them.

---

## Future work

Named backoff strategies, exception-type lists (`retryOn`/`ignoreOn`) and retrying based on the returned value are not
implemented and not scheduled.

# Spec — Timeout

Stops waiting for an operation that does not complete within a configured duration.

```java
var timeout = Timeout.of("payment-timeout", TimeoutConfig.of(Duration.ofSeconds(2)));
```

---

## Behavior

The operation runs on a new virtual thread. If it finishes within the limit, the caller gets its value or its exception,
unchanged. If the limit passes first, the caller immediately gets `ResilientTimeoutException`.

On expiry the operation's thread is interrupted. An operation that ignores the interruption keeps running in the
background, and its result is discarded.

With `cancelOnTimeout` set to false, the thread is not interrupted on expiry and the operation finishes on its own. The
caller still gets the exception immediately. This is useful when the operation holds resources that must be released
cleanly.

Because the operation runs on another thread, plain `ThreadLocal` values of the caller are not visible to it.

### Cancelled caller

If the calling thread is interrupted while it waits, the operation's thread is interrupted and the caller gets
`CancelledException`. This happens even with `cancelOnTimeout` set to false, which only governs expiry. No
`TimeoutEvent` is emitted, since the deadline did not pass.

An expired deadline and a cancelled caller both reach the operation's thread as an interrupt. Timeout marks the deadline
as expired before interrupting, so a CircuitBreaker inside it can record the first as a failure and ignore the second.
The mark is internal and also visible through nested Timeouts. It is set on every expiry, also with `cancelOnTimeout`
set to false, because a Retry inside uses it to stop.

Layers inside an expired Timeout can therefore throw `CancelledException` on the operation's thread. Nobody outside sees
it: the caller already got `ResilientTimeoutException`.

### Waiting for a permit

In the recommended order, Bulkhead sits inside Timeout, so waiting for a permit uses up Timeout's limit. If the limit
passes during that wait and the operation never ran, the cause is a full Bulkhead rather than a slow downstream.
The caller gets `BulkheadFullException`, which a CircuitBreaker outside ignores.

A RateLimiter inside a Timeout works in the same way, with `RateLimitExceededException`. If the call needs several
permits, it gets the rejection of the pattern it was waiting for. Below, "rejection" is either of the two.

With a Retry in between, an earlier attempt may already have run. The caller then gets `ResilientTimeoutException`:
A rejection would say that nothing happened downstream, and repeating the call could duplicate its effects.

| When the limit passes while waiting for a permit | The caller gets             | Timeout emits                              | The inner pattern emits |
|--------------------------------------------------|-----------------------------|--------------------------------------------|-------------------------|
| The operation never ran                          | The rejection               | `Failed` with it, and no abandoned event   | `Rejected`              |
| An earlier attempt ran                           | `ResilientTimeoutException` | `TimedOut`                                 | `Rejected`              |

- Getting the permit and the deadline passing are decided against each other exactly once. An operation reported as
  rejected never starts later.
- A wait that ended without a permit right before the limit counts too, because its rejection may still be on its way to
  the caller. Otherwise, a `maxWait` close to the limit would sometimes turn a full Bulkhead into a timeout. It stops
  counting once a Retry decides to try again.
- With a custom pattern inside the Timeout, only the limit passing **during** the wait gives a rejection. A custom
  pattern may catch the rejection and do something else, so afterwards the result is a timeout.
- When in doubt about whether the operation ran, the result is a timeout.
- This only applies to patterns combined with `Policy`. For patterns nested by hand, as in
  `timeout.call(() -> bulkhead.call(...))`, the lambda is the user's own code and may have done something before it
  reached the Bulkhead, so the result is a timeout. A Bulkhead used inside the operation of a Policy is the same case.
- The last permit the call needs counts as the start of the operation, for every enclosing Timeout and not only the
  nearest one.
- With nested Timeouts, the outer one can expire while the call waits inside the inner one. The inner one then also
  reports the rejection, so a CircuitBreaker between them ignores the call.
- If the limit passes between two waits, the caller gets the timeout and the call does not go on.
- The wait ends on expiry even with `cancelOnTimeout` set to false, since there is no operation to finish cleanly.
- No further attempt starts once the limit has passed.

The two patterns coordinate through the same internal mark described above, which is not public API. They know that they
are combined because `Policy` passes each pattern a `ComposedOperation` (see `core.md`).

### Error handling

Timeout never turns an `Error` into an `Outcome`. It catches the `Error` on the operation's thread, emits
`TimeoutEvent.Failed`, and rethrows it unchanged on the caller's thread.

If the deadline had already passed, the caller has its answer, so the `Error` is reported with `AbandonedWorkerFailed`
and also logged, so that a fatal JVM condition leaves a trace even without listeners.

If the caller was cancelled, nobody receives the `Error` either. It is only logged, because a cancelled call emits no
`TimeoutEvent`.

---

## Configuration surface

`TimeoutConfig.of(Duration)`, refined with `withX` methods:

| Property          | Description                                                                                    | Default      |
|-------------------|------------------------------------------------------------------------------------------------|--------------|
| `timeout`         | Maximum time allowed for the operation. Must be > 0                                            | required     |
| `cancelOnTimeout` | Whether the operation's thread is interrupted on expiry                                        | true         |
| `clock`           | Source of event timestamps and elapsed times. The deadline always uses real time               | system clock |

The instance is created with `Timeout.of(name, config)`, and exposes `name()`, `config()` and `events()`.

---

## Events

Every `TimeoutEvent` carries the timestamp and `name()`.

| Event                      | When                                                    | Also carries |
|----------------------------|---------------------------------------------------------|--------------|
| `Succeeded`                | The operation completed within the limit                | `elapsed`    |
| `Failed`                   | The operation threw within the limit                    | `failure`    |
| `TimedOut`                 | The limit passed                                        | `timeout`    |
| `AbandonedWorkerSucceeded` | An operation that had timed out completed later         | —            |
| `AbandonedWorkerFailed`    | An operation that had timed out threw later             | `failure`    |

The abandoned-worker events are only for observability, since the caller already has its answer. The operation finishing
and the deadline passing are decided against each other exactly once, so an operation that finishes right at the limit
is reported either as on time or as abandoned, never as both or neither.

---

## Failure

Throws `ResilientTimeoutException` when the limit passes, with the name of the instance in `name()` and the configured
limit in `timeout()`. The operation may still be running.

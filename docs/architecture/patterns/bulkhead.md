# Spec — Bulkhead

Limits the number of concurrent calls to a resource. Protects the downstream service from being overwhelmed. Implemented
with a semaphore, since blocking a virtual thread is cheap.

```java
var bulkhead = Bulkhead.of("payments", BulkheadConfig.of(20).withMaxWait(Duration.ofMillis(50)));
```

---

## Behavior

Each call acquires one of a fixed number of permits before running the operation, and releases it when the operation
ends, whether it succeeds or fails.

If no permit is available, the caller waits up to `maxWait`. If none becomes free, the call is rejected. With `maxWait`
at zero, calls are rejected immediately when the limit is reached.

### Composition

A Bulkhead only limits concurrency if its permit is held for as long as the operation really runs. A Timeout **inside**
the Bulkhead breaks this: when it expires, the call returns and frees the permit while the operation may still be
running. Policy rejects that order. With the Timeout outside, the Bulkhead runs on the operation's own thread and frees
the permit when the operation really ends.

With a Retry outside, each attempt takes its own permit, and none is held during the backoff.

If an outer Timeout expires while the call waits for a permit, the wait ends and `Rejected` is emitted. The caller
gets `BulkheadFullException`, unless a Retry in between had already run an attempt or the patterns were nested by hand
instead of with `Policy`. In both cases it gets `ResilientTimeoutException`.

### Cancellation

If the thread is interrupted while waiting for a permit, `CancelledException` is thrown and no event is emitted. If it
was already interrupted before the call, the same happens even when permits are free.

---

## Configuration surface

`BulkheadConfig.of(int)`, refined with `withX` methods:

| Property             | Description                                                         | Default      |
|----------------------|---------------------------------------------------------------------|--------------|
| `maxConcurrentCalls` | Maximum number of concurrent executions. Must be >= 1               | required     |
| `maxWait`            | How long to wait for a permit before rejecting. Must be >= 0        | no wait      |
| `clock`              | Source of event timestamps. The wait always uses real time          | system clock |

The instance is created with `Bulkhead.of(name, config)`, and exposes `name()`, `config()`, `events()` and
`activeCalls()`, the number of permits in use at the moment of the read.

---

## Events

Every `BulkheadEvent` carries the timestamp and `name()`.

| Event       | When                                          | Also carries                    |
|-------------|-----------------------------------------------|---------------------------------|
| `Permitted` | A permit was acquired; the call will proceed  | `activeCalls`                   |
| `Rejected`  | No permit became available in time            | `maxConcurrentCalls`, `maxWait` |
| `Finished`  | The operation ended and released its permit   | `activeCalls`                   |

Concurrent events can arrive out of order, so the current number of calls is read from the instance, not from the last
event.

---

## Failure

Throws `BulkheadFullException` when no permit is available in time. Fields: name, max concurrent calls, max wait. The
operation was not executed.

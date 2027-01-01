# Spec — RateLimiter

Limits the frequency of calls over a time window. Callers wait for a permit; if none is available in time, the call is
rejected.

```java
var rateLimiter = RateLimiter.of("payments", RateLimiterConfig.of(100, Duration.ofSeconds(1)));
```

---

## Behavior

Up to `limit` permits are issued per `period`. At the start of each period the full count is restored. Unused permits do
not carry over.

If a permit is available, the call proceeds immediately. If not, the caller waits up to `maxWait`, and is rejected if no
permit can become available in that time. With `maxWait` at zero, it is rejected immediately. Waits are not rounded, so
a wait shorter than a millisecond is respected.

### Composition

In the recommended order, RateLimiter sits inside Retry and CircuitBreaker:

- Every real call uses up quota, retries included.
- With a `maxWait` above zero, the wait counts as part of the call's duration in the CircuitBreaker, so it can make a
  call slow.

This assumes outgoing calls. To limit **incoming** calls, put the RateLimiter outermost by hand with `Policy.compose`.

- If a Timeout outside expires while the call waits for a permit, the wait ends and `Rejected` is emitted. The caller gets
  `RateLimitExceededException`, unless an earlier attempt already ran or the patterns were nested by hand instead of
  with `Policy`. In both cases it gets `ResilientTimeoutException`.

### Cancellation

If the thread is interrupted while waiting for a permit, `CancelledException` is thrown and no event is emitted. If it
was already interrupted before the call, the same happens without using a permit.

### Extreme values

Windows and waits are measured in nanoseconds with `Clock.nanoTime()`, a monotonic reading, so changing the system
clock never moves a window or a deadline. Readings are only ever compared as differences, because a single one has no
meaning and may be negative. Huge durations never make a call throw:

- A `period` or `maxWait` too long to express in nanoseconds (about 292 years) is clamped to `Long.MAX_VALUE`.
- Adding up the time until the next window saturates at the `long` limits instead of overflowing. If the next window
  opens later than `maxWait` allows, the call is rejected immediately, without waiting.
- After an idle time of any length, the window advances by whole periods, so windows stay aligned with the moment the
  limiter was created.

---

## Configuration surface

`RateLimiterConfig.of(int, Duration)`, refined with `withX` methods:

| Property  | Description                                                       | Default      |
|-----------|-------------------------------------------------------------------|--------------|
| `limit`   | Maximum calls allowed per period. Must be >= 1                    | required     |
| `period`  | How often the permit count resets. Must be > 0                    | required     |
| `maxWait` | How long to wait for a permit before rejecting. Must be >= 0      | no wait      |
| `clock`   | Time source for windows, waits and event timestamps               | system clock |

The instance is created with `RateLimiter.of(name, config)`, and exposes `name()`, `config()`, `events()` and
`remainingPermits()`. The last one reads the live window: once the period has passed, it returns the full limit, even if
no call has arrived since. Reading it never uses a permit.

---

## Events

Every `RateLimiterEvent` carries the timestamp and `name()`.

| Event       | When                                         | Also carries       |
|-------------|----------------------------------------------|--------------------|
| `Permitted` | A permit was granted; the call will proceed  | `remainingPermits` |
| `Rejected`  | No permit could become available in time     | `estimatedWait`    |

---

## Failure

Throws `RateLimitExceededException` when no permit is available in time. Fields: name, limit, period, max wait and
`estimatedWait`, the time left until the next window when the call was rejected, as in the `Rejected` event. It lets the
caller answer with, for example, an HTTP `Retry-After`. It is not a guarantee: other calls can use up that window first.
The operation was not executed.

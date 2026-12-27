# Spec — RateLimiter

Limits the frequency of calls over a time window. Callers wait for a permit; if none is available within the configured
timeout, the call is rejected.

---

## Behavior

Permits are issued up to `limit` per `period`. At the start of each period the full permit count is
restored. Unused permits do not carry over to the next period.

When a call arrives, it attempts to acquire a permit. If one is available, the call proceeds immediately. If not, the
caller waits up to `maxWait`. If no permit becomes available within that window, the call is rejected.

`maxWait` of zero means reject immediately if no permit is available.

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

| Property  | Required | Description                                                                                                          |
|-----------|----------|------------------------------------------------------------------------------------------------------------------------|
| `name`    | yes      | Identifier used in events and exceptions (instance-specific). First positional argument of `of(name, limit, period)`, no wither |
| `limit`   | yes      | Maximum calls allowed per period                                                                                     |
| `period`  | yes      | How often the permit count resets                                                                                    |
| `maxWait` | no       | How long to wait for a permit before rejecting. Default: no wait                                                     |

---

## Events

Every `RateLimiterEvent` carries `name` (the identifier passed to `of(name, limit, period)`), in addition to the
fields below.

- **Permitted** — a permit was granted, call will proceed. Carries: remaining permits in this period.
- **Rejected** — no permit available within timeout. Carries: estimated time until next permit.

---

## Failure

Throws `RateLimiterException` when no permit is available within `maxWait`. Fields: name, limit, period, max wait.

# Spec — CircuitBreaker

Monitors call outcomes and opens the circuit when failure or slow-call rates reach configured thresholds. Prevents
calls to a degraded downstream service from propagating load.

---

## Behavior

The CircuitBreaker maintains a sliding window of the last N call outcomes. After each call it recalculates the failure
rate and the slow-call rate. If either rate reaches or exceeds its threshold, the circuit opens.

When open, all calls are rejected immediately without executing the operation. After a configured wait, the circuit
moves to half-open and allows a small number of test calls through. If those succeed without being too slow, the circuit
closes. Otherwise, it opens again.

A name is required. It appears in events and exceptions to identify which breaker fired.

### State machine

Three states:

- **Closed** — normal operation. All calls go through. Outcomes are recorded.
- **Open** — all calls rejected immediately. No operation is executed.
- **HalfOpen** — a limited number of test calls are permitted. Outcomes determine the next transition.

Transitions:

- `Closed → Open` when failure rate or slow-call rate reaches or exceeds its threshold, evaluated after the sliding
  window is full
- `Open → HalfOpen` after `waitDurationInOpenState` elapses
- `HalfOpen → Closed` when all permitted test calls succeed and their slow-call rate is below its threshold
- `HalfOpen → Open` when any permitted test call fails, when they all succeed but too many were slow, or when every
  permit has been issued and `maxWaitDurationInHalfOpenState` elapses since the last one

The sliding window is reset on `HalfOpen → Closed`, so a newly closed circuit starts evaluating from an empty window.
It is not reset when the circuit opens or moves to HalfOpen: HalfOpen never reads the window, it only counts its own
test calls.

The current state is inspectable at any time with `state()`, which returns a sealed `CircuitState`. `Open` carries the
timestamp it was entered and the remaining wait duration, and `HalfOpen` the test calls let through and how many
succeeded.

The three states are fixed, so a `switch` over them needs no `default` branch. Each one is a final class with read
methods and a package-private constructor, so a minor version can add data to it.

### Slow test calls

A circuit opened by slow calls must not close again while the downstream is still slow. Once every permitted test call
has finished without a failure, their slow-call rate is compared with `slowCallRateThreshold`, the same threshold used
in Closed. If the rate reaches it, the circuit reopens with the reason `SLOW_CALL_RATE_EXCEEDED`.

With the default threshold of 1.0, this only happens when every test call was slow. A failed test call still reopens the
circuit at once, without waiting for the others. Without `slowCallDurationThreshold`, no call is slow.

**Rejected alternative:** reopening on the first slow test call. One slow call would outweigh the tolerance the user
configured.

### HalfOpen time limit

A test call that never returns would keep its permit forever, leaving the circuit with no way out of HalfOpen. Once
every permit has been issued, the circuit waits `maxWaitDurationInHalfOpenState`, counted from the last permit, and
then reopens. Each test call gets at least that long, however far apart the calls arrive. While permits remain, the
wait does not apply.

The limit is checked when the next call arrives, without a background thread, so `state()` keeps reporting HalfOpen
until then. That call is rejected as Open. The breaker does not cancel the hung test call: its outcome is stale if it
ever returns. A healthy operation that normally takes longer than the limit keeps reopening the circuit, so the value
must be above its expected duration.

### HalfOpen admission under concurrent bursts

`permittedCallsInHalfOpenState` caps admission for calls that are evaluated *while the circuit is observed to be
HalfOpen*. It is not a hard cap on a logical burst of concurrent calls: once enough admitted test calls succeed to
close the circuit, `HalfOpen → Closed` happens immediately, and Closed admits unconditionally by design. Other calls
from the very same burst that make their first admission check only after that transition are evaluated against the
new Closed state, not the HalfOpen episode they raced against, and are admitted like any other Closed call.

Under heavy concurrent contention with fast operations, this can let more calls through than
`permittedCallsInHalfOpenState` for a single HalfOpen episode. This is an inherent trade-off of a lock-free admission
check with no synchronization barrier between callers: bounding it exactly would require callers to register intent
before the breaker decides to close, which is not part of the calling contract (same limitation other lock-free
circuit breaker implementations have). In practice this only matters for calls racing the exact HalfOpen-to-Closed
transition instant — normal traffic is spread out enough in time that the boundary is never contended this way.

The `HalfOpen → Open` direction races the same way, mirrored. Several admitted trial calls can be in flight at once
(up to `permittedCallsInHalfOpenState`, or slightly more per the admission race above), and any one of them failing
must reopen the circuit. Resolution is first-CAS-wins on the shared HalfOpen state: the first trial call whose
outcome successfully swaps it for a new Open state is the failure that "wins" — its reason is what the `Opened`
event reports, and its instant becomes `openedAt`. This is a race to *record* an outcome, not a race to *start* a
call, so the winning failure is not necessarily the first trial call that was admitted.

The other admitted trial calls are never aborted: the breaker has no cancellation mechanism for a call it has
already let through, so every admitted trial call always runs to completion regardless of what the state does in
the meantime. Every admitted call remembers the state generation that admitted it, and its outcome is only
attributed to that generation. If the circuit has since moved on, the call is *stale*: a call admitted while Closed
that finishes after the circuit went Open and HalfOpen, or a trial call whose HalfOpen episode already ended. A stale
call is not added to the sliding window and never evaluates a transition, so it can neither close nor reopen a
generation in which it never held a permit. A call still in its own generation whose shared state was already swapped
out by the winning failure fails its compare-and-swap and is a no-op — whether that outcome was itself a failure (no
second `Opened` event, `openedAt` is not pushed later by a straggler) or a success (it does not spuriously count
toward closing a circuit that is already Open). Exactly one `Opened` event is emitted per HalfOpen episode, no matter
how many admitted trial calls fail.

A stale call is still reported via `CallRecorded`, with its real outcome and elapsed time, because the call really
happened: every call that runs emits exactly one `CallRecorded`, except those that are never recorded: calls ignored via
`ignoreOn`, calls cancelled by the caller, and calls that an inner Bulkhead, RateLimiter or custom pattern rejected. For
metrics this means the call counter and the duration timer count every call, stale ones included,
while the failure-rate gauge and every breaker decision only consider the sliding window, which holds calls of the
current generation. The counters therefore never reconcile with the window, which only covers the last N calls
anyway.

This is the same single-permit-per-trial admission model as the Closed race, mirrored rather than contradicted:
calls that make their first admission check only after the flip to Open see Open and are rejected (or start
waiting out `waitDurationInOpenState`), instead of being incorrectly granted a HalfOpen permit against a budget
that has already been decided. Where the Closed side is permissive by design (post-transition calls are admitted
unconditionally), the Open side is restrictive by design (post-transition calls are rejected outright) — both sides
are just the current state, freshly re-checked at admission time, doing what it always does.

### Rate thresholds

Both thresholds are expressed as fractions between 0.0 (exclusive) and 1.0 (inclusive). A value of `0.5` means 50%.
A threshold is met when the rate is greater than or equal to it.

- **Failure rate** — fraction of calls that threw a recorded exception
- **Slow-call rate** — fraction of calls that exceeded `slowCallDurationThreshold`

Thresholds are only evaluated once the sliding window has accumulated enough calls. Before that, the circuit stays
closed regardless of outcomes.

### Exception filtering

`recordOn` defines which exception types count as failures. `ignoreOn` defines which are never recorded. `ignoreOn`
takes precedence — an exception matched by both is ignored.

Both lists are matched against the operation's own exception, also when a Retry or a Timeout sits inside the breaker,
because no pattern wraps it. For a `CancelledException`, they are matched against its cause.

A `RejectedException` is always ignored, even if `recordOn` covers it: the call never reached the downstream, so it
says nothing about its health. This includes `BulkheadFullException`, `RateLimitExceededException` and the rejections of
a custom pattern. The exception is `CircuitBreakerOpenException`: an inner circuit is open because its downstream is
failing, so it counts as any other failure.

When `recordOn` is set, an exception that matches neither `recordOn` nor `ignoreOn` does not count as a failure: it
is recorded as a successful call (it enters the window as a non-failure, emits a successful `CallRecorded`, and in
HalfOpen counts as a passed test call). The exception still reaches the caller unchanged. To keep such an exception
out of the circuit's accounting altogether, list it in `ignoreOn`.

`recordOn` only filters the exceptions of the operation. Two exceptions come from a pattern inside the breaker, and
count as failures even if `recordOn` does not list them: `ResilientTimeoutException` and `CircuitBreakerOpenException`.
Otherwise, a breaker that only records `IOException` would stay closed in front of a hung service, and timed-out test
calls would close it. `ignoreOn` still applies to both.

An ignored call is neither a success nor a failure: it is not added to the sliding window, emits no `CallRecorded`,
and never evaluates a transition. The exception still reaches the caller unchanged (`call()` throws it, `outcome()`
returns it as a `Failure`). In HalfOpen, an ignored call gives its test-call permit back, so another call can be the
test call; otherwise a HalfOpen episode whose permits all went to ignored calls would reject every call forever. The
circuit stays HalfOpen for as long as every call is ignored, since there is no signal about the downstream either way
(the Closed equivalent: the window never fills, so the circuit never opens). A stale call (see above) holds no permit
of the current generation, so it gives nothing back.

### Cancelled calls

A call that fails after its caller cancelled it is ignored, in the same way as an exception in `ignoreOn` and also when
`recordOn` covers the exception: an impatient client says nothing about the health of the downstream. The caller gets
`CancelledException`. A call whose thread was already interrupted is not admitted and never takes a test-call permit.

- A Timeout outside the breaker also interrupts the call when its deadline passes. That is recorded as a failure,
  because the downstream was too slow. Ignoring it would keep the circuit closed in front of a hung service. It does not
  depend on `recordOn`, which only sees the interruption, but `ignoreOn` still applies. If the call was still waiting
  for its first permit, it never ran, so it ends as a rejection and is ignored.
- An operation that throws `InterruptedException` counts as cancelled. One that catches it and throws something else
  without restoring the interrupt flag hides the cancellation, so the call is recorded as a failure.
- A caller that enforces its own deadline by cancelling is indistinguishable from any other cancellation. Use a Timeout
  for slow calls to count.
- A cancelled call that still returns a value is recorded normally, and an `Error` is always recorded as a failure.

### Composition

In the recommended order, the breaker sits inside Retry and outside Timeout, so it measures **each attempt**:

- Backoff is not measured, so a retried call is not slow just because it waited.
- Every attempt is recorded, so the circuit opens sooner than if it saw each retried call once.
- A RateLimiter inside the breaker with a `maxWait` above zero adds its wait to the measured duration.

### Result predicate

A result predicate (`recordOnResult`) can also record a failure based on the return value, even if no exception was
thrown. A predicate that throws is treated as returning `false`: the call is recorded as successful, so a broken
predicate never turns a successful call into a reported failure. If the predicate throws an `Exception`, it is
logged as a warning. If it throws an `Error`, or any other `Throwable` that is not an `Exception`, the call is
recorded as successful first and what it threw then propagates.

The result predicate is configured with the result type it applies to, `withRecordOnResult(Response.class, r ->
r.status() >= 500)`, because one circuit can protect calls with different result types. A result of any other type, or
`null`, is never tested and counts as successful. A primitive type such as `int.class` works as its wrapper, because
results are always objects. Only one predicate is active: a later call replaces it.

Both lists only take `Exception` types, so `Error` is never matched by them — it isn't a business failure. A
`java.lang.Error` signals a condition the JVM itself may not recover from, so it is never wrapped into
`Outcome.Failure`; it always propagates uncaught on the calling thread (library-wide convention, see "Error handling" in
`docs/architecture/ARCHITECTURE.md`). An `Error` thrown by the operation is still recorded as a failed call before
propagating, so the circuit's accounting stays consistent: in HalfOpen it resolves the consumed test-call permit
(counted as a failed test call), so it cannot leak the HalfOpen budget; in Closed it enters the sliding window as a
failure and counts toward the failure rate like any other recorded failure.

Each call is recorded exactly once. An `Error` thrown while the call is being recorded — for example by a listener
handling `CallRecorded` — propagates to the caller, but it does not change how that call was recorded, and the
transition that call triggers is still evaluated: a HalfOpen test call is never left unresolved.

---

## Configuration surface

`CircuitBreakerConfig.defaults()`, refined with `withX` methods:

| Property                         | Description                                                                 | Default       |
|----------------------------------|-----------------------------------------------------------------------------|---------------|
| `failureRateThreshold`           | Fraction of failures that opens the circuit. Must be in (0.0, 1.0]          | 0.5           |
| `slowCallRateThreshold`          | Fraction of slow calls that opens the circuit. Must be in (0.0, 1.0]        | 1.0           |
| `slowCallDurationThreshold`      | A call taking longer than this is slow. Must be >= 0                        | no limit      |
| `slidingWindowSize`              | Number of calls used to calculate the rates. Must be >= 1                   | 10            |
| `waitDurationInOpenState`        | Time in Open before moving to HalfOpen. Must be >= 0                        | 60 s          |
| `permittedCallsInHalfOpenState`  | Test calls allowed in HalfOpen. Must be >= 1                                | 3             |
| `maxWaitDurationInHalfOpenState` | Wait for test calls once all permits are issued. Must be > 0                | 60 s          |
| `recordOn`                       | Exception types that count as failures                                      | any Exception |
| `ignoreOn`                       | Exception types that are not recorded                                       | none          |
| `recordOnResult`                 | Result type and predicate that record a failure based on the returned value | none          |
| `clock`                          | Time source, for example a manual clock in tests                            | system clock  |

Invalid values are rejected when the configuration is built: `IllegalArgumentException` for an out-of-range value,
`NullPointerException` for `null`.

The instance is created with `CircuitBreaker.of(name)` or `CircuitBreaker.of(name, config)`, and exposes:

- `name()`, `config()` and `events()`, like every pattern
- `state()` — the current state (Closed, Open or HalfOpen). Open carries when it opened and the remaining wait,
  and HalfOpen carries `permitsIssued` and `successfulTestCalls`, named as in the `Closed` event
- `failureRate()` — the failure rate of the current sliding window, or 0.0 while it is empty

---

## Key Concepts

### `name` vs `patternName()`

- **`name`**: Instance-specific identifier (e.g., `"payment-service-cb"`). Appears in events, exceptions and metrics. It
  is not enforced unique, because there is no registry to check it against, but two instances sharing a name cannot be
  told apart.
- **`patternName()`**: Type identifier, always `"circuit-breaker"`. Used to group by pattern type, independent of the
  instance.

---

## Events

Every `CircuitBreakerEvent` carries the timestamp and `name()`.

| Event          | When                                                                  | Also carries                           |
|----------------|-----------------------------------------------------------------------|----------------------------------------|
| `Opened`       | The circuit moved to Open                                             | `reason`                               |
| `Closed`       | The circuit moved to Closed                                           | `successfulTestCalls`                  |
| `HalfOpened`   | The circuit moved to HalfOpen                                         | —                                      |
| `CallRecorded` | A call was recorded. Not emitted for ignored or cancelled calls       | `successful`, `elapsed`, `failureRate` |
| `Rejected`     | A call was rejected without running                                   | `phase` (`OPEN` or `HALF_OPEN`)        |

Reasons for `Opened`:

| Reason                    | From             | Meaning                                                                          |
|---------------------------|------------------|----------------------------------------------------------------------------------|
| `FAILURE_RATE_EXCEEDED`   | Closed           | The window's failure rate reached its threshold. Reported if both rates did      |
| `SLOW_CALL_RATE_EXCEEDED` | Closed, HalfOpen | The slow-call rate of the window, or of the test calls, reached its threshold    |
| `TEST_CALL_FAILED`        | HalfOpen         | A test call failed                                                               |
| `HALF_OPEN_TIMEOUT`       | HalfOpen         | `maxWaitDurationInHalfOpenState` elapsed                                         |

---

## Failure

Throws `CircuitBreakerOpenException` when a call is rejected: either the circuit is Open, or it is HalfOpen and every
test-call permit has already been issued. Fields: name, opened at, remaining wait. `openedAt()` and
`remainingWait()` return `Optional`: both are present for an Open rejection and empty for a HalfOpen one, which has
nothing equivalent to report.

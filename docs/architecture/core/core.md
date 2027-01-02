# Spec — Core types

These types are the foundation of the entire API. Every pattern depends on them.

---

## Resilient

The abstract class extended by every pattern and by Policy. It offers four ways to run an operation:

- **`call()`** — runs on the calling thread. Returns the value, or throws.
- **`run()`** — same as `call()`, for an operation that returns nothing.
- **`outcome()`** — same as `call()`, but returns a sealed `Outcome` instead of throwing.
- **`callAsync()`** — same as `call()`, on a new virtual thread. Returns a `CompletableFuture`.

```java
public abstract class Resilient {
    public abstract <T, X extends Exception> T call(Operation<T, X> operation) throws X;
    public final <X extends Exception> void run(VoidOperation<X> operation) throws X;
    public final <T, X extends Exception> Outcome<T> outcome(Operation<T, X> operation);
    public final <T, X extends Exception> CompletableFuture<T> callAsync(Operation<T, X> operation);

    public String patternName();        // "custom"
    public PatternKind patternKind();   // CUSTOM
    public boolean hasOwnDeadline();    // false

    @FunctionalInterface
    public interface Operation<T, X extends Exception> { T execute() throws X; }

    @FunctionalInterface
    public interface VoidOperation<X extends Exception> { void execute() throws X; }
}
```

A pattern implements only `call()`. The others are final and built on it, so they can never report the same failure
differently.

`run()` exists because a lambda that returns nothing, such as `() -> mail.send()`, is not an `Operation`. To the pattern
it is a `call()` that returns `null`, so the `recordOnResult` of a CircuitBreaker never applies to it. `outcome()` and
`callAsync()` have no such variant: there, the operation has to return `null`.

Any single pattern and any composed Policy are interchangeable as a Resilient — callers do not need to know which they
hold.

The result type belongs to each call, not to the instance. One CircuitBreaker, Bulkhead or RateLimiter can therefore
protect every operation of a service, whatever each one returns, and keep a single shared state.

`patternKind()` returns an enum (`RETRY, TIMEOUT, CIRCUIT_BREAKER, BULKHEAD, RATE_LIMITER, CUSTOM`) that Policy uses to
validate composition order. Users cannot add values, but a minor version can, together with a new pattern. It is distinct
from `patternName()`, a label for observability.

`hasOwnDeadline()` tells Policy whether a pattern that retries has a limit for all its attempts together, so that a
Timeout around it needs no warning. Retry overrides it (see `retry.md`), and Policy answers for the patterns it
contains. Timeout returns false on purpose: inside a Retry it limits each attempt, and not the whole call.

### Checked exceptions

`X` is the checked exception the operation can throw, and `call()` declares the same one. A lambda that throws none
needs no `try`, and an `IOException` reaches the caller typed, also through a Policy.

The type is only visible in `call()` and `run()`. `outcome()` and `callAsync()` carry the exception as a `Throwable`.

**Accepted cost:** an operation that throws two unrelated checked exceptions is inferred as `Exception`.

---

## Failure contract

One rule covers every pattern, alone or composed: **a pattern does not change what the layer outside it sees, unless the
pattern itself made the decision.**

- If the operation failed, its exception comes out unchanged, never wrapped.
- The library throws its own exception only when it decides: a rejection, an expired deadline or a cancellation.
- `outcome()` returns `Failure(e)`, where `e` is the same exception `call()` throws.
- `callAsync()` completes the future with that same `e`. `join()` delivers it inside a `CompletionException`, and
  `get()` inside an `ExecutionException`.

| Situation, alone or composed                                             | `call()` throws               | `outcome()`                     | `callAsync()`                                        |
|--------------------------------------------------------------------------|-------------------------------|---------------------------------|------------------------------------------------------|
| The operation fails                                                      | the original                  | `Failure(original)`             | fails with the original                              |
| Retry runs out of attempts, or does not retry                            | the last failure of an attempt that ran | `Failure(original)`             | fails with the original                              |
| Timeout expires                                                          | `ResilientTimeoutException`   | `Failure` with it               | fails with it                                        |
| Circuit open, or no permits left in HalfOpen                             | `CircuitBreakerOpenException` | `Failure` with it               | fails with it                                        |
| Bulkhead full, also if an outer Timeout expires while waiting for a permit and the operation never ran | `BulkheadFullException`       | `Failure` with it               | fails with it                                        |
| Rate limit exceeded                                                      | `RateLimitExceededException`  | `Failure` with it               | fails with it                                        |
| Thread interrupted before the call, in a wait, a backoff or an attempt   | `CancelledException`          | `Failure` with it               | fails with it                                        |
| `future.cancel(true)`                                                    | n/a                           | n/a                             | `CancellationException`; the thread is interrupted   |
| `null` operation                                                         | `NullPointerException`        | throws `NullPointerException`   | throws `NullPointerException`                        |
| The operation throws an `Error`                                          | the `Error`                   | throws the `Error`              | the future fails, and the worker rethrows the `Error` |

In a Policy, each layer sees what a caller of the layer inside it would see. This is verified with law tests over every
pair of patterns.

### Rejections

**A `RejectedException` only reaches the caller if the operation never ran.** The caller can therefore repeat a rejected
call without risk of duplicating its effects.

A chain can break this when one attempt runs and a later one is rejected, so two patterns take care of it:

- **Retry** throws the failure of the last attempt that ran, instead of the rejection that ended the loop.
- **Timeout** reports a timeout, instead of a full Bulkhead, if an earlier attempt had already run.

The library recognizes a rejection by its type. If the operation itself uses another protected call and lets its
`RejectedException` out, the outer patterns treat it as their own rejection. Translate it inside the operation if the
difference matters.

### Null operation

A `null` operation is a programming error, not a failure of the operation. Every method throws `NullPointerException` at
once, before the pattern counts, records or emits anything.

### Cancellation

A cancelled call always ends in `CancelledException`, with the thread's interrupt flag set, whatever phase it was in:

- **Before the call.** If the thread is already interrupted, the operation does not run, and no permit or attempt is
  used.
- **While the pattern waits** for a permit, a backoff or a worker.
- **During an attempt.** If the operation fails while the flag is set, or throws `InterruptedException`, the call was
  cancelled. Throwing `InterruptedException` usually clears the flag, so the pattern sets it again.

The cause of `CancelledException` is the operation's failure, if there was one. A `CancelledException` from an inner
layer passes through unchanged; it is not wrapped again.

An operation that returns a value despite the interrupt has succeeded: the caller gets the value.

An expired Timeout is not a cancellation, even though it interrupts the operation's thread: its caller gets
`ResilientTimeoutException`.

Completing the future of `callAsync()` in any way other than `cancel`, such as `orTimeout`, does not stop the operation.

---

## Outcome

A sealed type representing the result of a protected operation. The compiler enforces handling both variants:

- **Success** — the operation completed normally. Carries the return value.
- **Failure** — the call failed. Carries exactly what `call()` would have thrown.

`fold` turns either one into a single value. `outcome()` captures every `Exception`; an `Error` propagates (see "Error
handling" in `ARCHITECTURE.md`).

A timeout is matched by its exception type: `case Failure(ResilientTimeoutException t)`.

---

## Exceptions

All library exceptions are unchecked and carry their context as typed fields, not only in the message.

```java
public abstract sealed class ResilientException extends RuntimeException
        permits RejectedException, ResilientTimeoutException, CancelledException {}
```

| Exception                     | Meaning                                                 | Key fields                           |
|-------------------------------|---------------------------------------------------------|--------------------------------------|
| `RejectedException`           | Abstract. The operation never ran                       | name                                 |
| `CircuitBreakerOpenException` | Rejected by a CircuitBreaker                            | name, open since, remaining wait     |
| `BulkheadFullException`       | Rejected by a Bulkhead                                  | name, max concurrent calls, max wait |
| `RateLimitExceededException`  | Rejected by a RateLimiter                               | name, limit, period, max wait, estimated wait |
| `ResilientTimeoutException`   | The deadline passed. The operation may still be running | instance name, configured limit      |
| `CancelledException`          | The thread was interrupted                              | cause: the operation's failure, if any |

`RejectedException` is `non-sealed`, so a custom pattern can add its own rejection. The other two are final.

`catch (ResilientException e)` covers every decision of the library, but not the failures of the operation.

`InvalidPolicyException` reports a programming error when a Policy is built, not the result of a call, so it extends
`RuntimeException` directly.

---

## Clock

```java
public interface Clock {
    Instant instant();
    long nanoTime();
    void sleep(Duration duration) throws InterruptedException;
}
```

`instant()` is only for timestamps. Elapsed time is measured with `nanoTime()`, which system clock changes do not
affect. The clock is part of each pattern's configuration.

---

## Events

```java
public interface ResilienceEvent {
    Instant timestamp();
    String patternName();
    String name();
}

public interface EventStream<E extends ResilienceEvent> {
    Subscription subscribe(Consumer<? super E> listener);
}

public interface Subscription extends AutoCloseable { void close(); }
```

Metrics use `Subscription` too, for a pattern that is bound to them.

`ResilienceEvent` is open, so custom patterns can define their own events. `name()` identifies the instance, so a
listener shared by several patterns does not need to check each type.

Every pattern exposes `events()`. Its behavior is the same in all of them:

- Listeners run synchronously, on the thread that emits the event.
- An `Exception` thrown by a listener is logged and ignored. It never affects the call or the other listeners. The log
  has the type of the event and the name of the pattern, but not the failure of the operation, which can contain personal
  data.
- `subscribe` and `close` can be called from any thread, also while calls are running.
- `close()` removes only that subscription. Subscribing the same listener twice delivers each event twice.

### Evolution

Each pattern's event interface is sealed, and each event is a final class with read methods and a package-private
constructor. New event types, new read methods and new enum values can appear in a **minor** version, so a `switch` over
events or their enums needs a `default` branch to keep compiling.

**Accepted cost:** users cannot build events by hand. To test a listener, trigger the event with the real pattern and a
`ManualClock`.

---

## Composed operations

```java
public interface ComposedOperation<T, X extends Exception> extends Resilient.Operation<T, X> {
    boolean goesThrough(PatternKind kind);
}
```

Whatever composes patterns, such as `Policy`, passes a `ComposedOperation` to each pattern that has another one inside.
The innermost pattern receives the operation itself. `goesThrough` says whether a pattern of that kind is still ahead.

Without it, a pattern cannot tell running the next pattern, which has no effects by itself, from running code of the
user, which may have them. Timeout needs to know before it can say that an operation never ran.

It is in the `spi` package because `Policy` and the patterns are in modules that do not depend on each other.

---

## Design rationale

**Typed checked exceptions.** Plain I/O code throws checked exceptions, and Retry retries `IOException` by default, so
operations must be able to throw them.

**`outcome()` for callers who prefer no exceptions.** It offers a Result style without forcing it on everyone.

| Rejected alternative                                 | Reason                                                                                 |
|------------------------------------------------------|----------------------------------------------------------------------------------------|
| Keeping `RetryExhaustedException`                    | Policy and CircuitBreaker would still need special cases to unwrap it, and adding a Retry would break existing `catch` blocks |
| `throws Exception` on `call()`                       | Forces a generic `catch` on every caller                                               |
| Unchecked exceptions only                            | Forces every I/O call to be wrapped, which hides the exception Retry looks for         |
| An interface with default methods                    | Any implementation could override `outcome()` and break the contract                   |
| `Outcome.TimedOut`                                   | A second way of saying `Failure(ResilientTimeoutException)`                            |
| A type parameter on the instance (`Resilient<T>`)    | Splits the state of a stateful pattern per result type                                 |
| A second `call()` for operations that return nothing | `call(api::fetch)` would stop compiling when `fetch` has overloads                     |
| Events as records                                    | Each new field would break constructors and record patterns                            |

**Accepted costs:** a custom pattern has to extend `Resilient`, and the number of attempts is only available in events.

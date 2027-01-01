# Architecture — resiliencia

Cross-cutting decisions that don't belong to a single pattern spec. This is a living document — edited in place as
decisions change, not superseded by new files. Pattern-specific behavior and rationale live in
`docs/architecture/patterns/`.

---

## Virtual threads as the implementation foundation

Virtual threads (Java 21+) are not an option — they are the central implementation mechanism.

- Timeouts are implemented via virtual thread interruption, not `ScheduledExecutorService`
- Bulkhead uses semaphores, not thread pool sizing — blocking a VT is cheap
- No `ExecutorService` with platform threads is created in core modules
- Pattern composition (`Policy`) currently uses **plain virtual-thread interruption**, not structured concurrency —
  structured concurrency is a preview API in Java 21, and requiring `--enable-preview` is not
  acceptable to place on every consumer of a Java 21-targeted library.

**Rejected alternatives:** platform thread pools (adds nothing new, limits scale); a fully reactive API à la
Reactor/RxJava (accidental complexity, external deps, unnecessary once VT is available); making VT optional (adds
implementation/testing complexity for no benefit given the Java 21+ floor).

**Trade-off accepted:** Java 21 minimum, no support for earlier versions. Some frameworks aren't yet fully optimized
for VT — documented as a risk in the README for users integrating resiliencia in those contexts.

---

## Configuration is a value, the pattern instance holds the state

Each pattern has two types:

- **`XConfig`** — an immutable value with every option. Each `withX` method returns a new one and never changes the
  receiver.
- **The pattern** — created once from a name and a configuration. It holds the live state and the event subscribers, and
  exposes `name()`, `config()` and `events()`.

```java
var config = CircuitBreakerConfig.defaults().withFailureRateThreshold(0.3);
var circuitBreaker = CircuitBreaker.of("payments", config);
circuitBreaker.events().subscribe(event -> log.info("{} at {}", event.name(), event.timestamp()));
```

Every pattern is created with `of(name, config)`. The ones whose options all have defaults, Retry and CircuitBreaker,
also offer `of(name)`. The other three need a value with no sensible default, which their configuration requires:
`TimeoutConfig.of(Duration)`, `BulkheadConfig.of(int)` and `RateLimiterConfig.of(int, Duration)`.

Pattern instances are thread-safe, reusable and suitable for dependency injection. Only the list of subscribers can
change after creation, and it is safe to change from any thread.

Every time option is a `Duration`. An option that can be left unset is read as an `Optional`.

**Why separate them:** when options lived on the instance, every `withX` method had to return a new instance with new
state. Adding a listener to a CircuitBreaker silently produced another circuit.

**Rejected alternatives:**

- Sharing the state between copies made with `withX`: two copies with different limits would compete for one semaphore
  or one window.
- A mutable builder: a configuration value can be shared and refined without `build()`.
- Annotations as the main API: they need a framework at runtime. They remain an optional layer in the integration
  modules.

---

## Final classes, not records

Patterns, configurations, events and circuit states are final classes.

- A record's canonical constructor, accessors and record pattern are all public API, so adding an option or a field
  would break existing code.
- On a pattern, a record would also expose live, concurrently modified state.

Patterns define no `equals()` or `hashCode()`: each instance is compared by identity.

Records remain in use for closed values that will not grow, such as `Outcome.Success` and `Outcome.Failure`.

---

## Java Module System (JPMS) from day one

Every module has `module-info.java` from its first commit, since Java 21 makes JPMS always available. `internal/`
packages are never exported — enforced by the compiler, not by convention. Core exports `api/` and
`spi/`, and `resiliencia-patterns` exports one package per pattern.

Tests may need `--add-opens` to reach package-private internals; production code must never do this. If a framework
integration needs `opens` for reflection, that goes in the integration module, not in core.

**Rejected alternatives:** skipping module-info now and adding it later (retrofitting JPMS after users depend on
internals is expensive — doing it from day one, even at extra setup cost, is the cheaper path); module-info only in
core (consistency across modules matters more than saving initial effort).

---

## jcstress for concurrency correctness

Resilience patterns have real shared, concurrently-modified state (`CircuitBreaker` state, `Bulkhead` semaphore,
`RateLimiter` counters). JUnit with `Thread`/`ExecutorService` cannot reliably surface race conditions — they're
non-deterministic and may not reproduce in CI.

`jcstress` lives in its own `resiliencia-stress` module:

- Not published to Maven Central
- Run by CI only on pull requests to `main` that touch core, patterns or stress code; not on `develop`, after a merge
  or when publishing
- Complementary to JUnit, not a replacement

**Rejected alternatives:** JUnit-only concurrency tests (insufficient — can pass in CI, fail under real load); Thread
Weaver (discontinued; jcstress is the active Oracle/OpenJDK successor); no explicit concurrency testing (unacceptable
given thread-safety is part of the library's value proposition).

---

## No global registry

Users create and own their pattern instances directly. There is no `CircuitBreakerRegistry.ofDefaults()`, no static
`CircuitBreaker.getInstance("name")`. This avoids resilience4j's concrete problems: hidden singleton state that's
hard to replace in tests, name collisions between unrelated components in the same JVM, multi-tenant workarounds, and
framework integrations fighting over registry ownership.

Framework integrations (Spring, Quarkus, etc.) may build their own registry concept — but that lives in the
integration module, not in `resiliencia-core` or `resiliencia-patterns`.

**Rejected alternatives:** global registry with opt-out (opt-out defaults get ignored in practice — the antipattern
ships and gets used regardless).

---

## One failure contract

A pattern does not change what the layer outside it sees, unless the pattern itself made the decision. A failure of the
operation reaches the caller as the original exception, and the library throws its own only for a rejection, an expired
deadline or a cancellation. The full contract is in `docs/architecture/core/core.md`.

This makes composition part of the contract, instead of something each pattern solves on its own. It is verified with
law tests over every pair of patterns.

---

## Exception classification: transient vs. permanent failures

Retry only repeats failures that are likely to be transient, such as I/O errors, and CircuitBreaker lets users choose
which exceptions count as failures. Both see the operation's own exception, because no pattern wraps it. The rules are
in each pattern's spec.

---

## Maven module strategy

Multiple Maven modules with clear responsibilities, unified versioning (all share one release cycle and version
number):

```
Core (no external deps):        resiliencia-core, resiliencia-patterns, resiliencia-compose
Observability (optional):       resiliencia-metrics, resiliencia-micrometer, resiliencia-opentelemetry
Framework integrations (opt.):  resiliencia-spring, resiliencia-quarkus, resiliencia-micronaut
Developer modules (not the lib):resiliencia-test, resiliencia-stress, resiliencia-examples
```

`resiliencia-stress` and `resiliencia-examples` live in the repo but are explicitly excluded from deploy — not
published to Maven Central. `resiliencia-compose` brings `resiliencia-core` transitively, but not
`resiliencia-patterns`: Policy composes any `Resilient` and does not depend on the concrete patterns. Users of Policy
with the built-in patterns declare both modules.

**Rejected alternatives:** a single `resiliencia` artifact (would force every user to pull in Spring, Micrometer,
OTel even if unused — classpath bloat and version-conflict risk); independently-versioned modules (adds release
complexity with no clear benefit at this stage; can be revisited if integration modules end up needing a different
lifecycle than core).

---

## Error handling: `Error` is never treated as a business outcome

Patterns catch `Exception`, never `Error`. A `java.lang.Error` (`OutOfMemoryError`, `StackOverflowError`, etc.)
signals a condition the JVM itself may not recover from — it is not a result a caller should receive back through
`Outcome.Failure` or retry/filter logic, and library code must not pretend otherwise. This matches resilience4j's
behavior and is deliberate, not an oversight.

The same rule covers a `Throwable` that is neither an `Exception` nor an `Error`. Java code cannot declare one in an
operation, but Kotlin, Scala or Lombok can throw it. Everything below about `Error` applies to it too.

Concretely, across `resiliencia-patterns`:

- `outcome()` is implemented once, in `Resilient`, and only catches `Exception`. An `Error` thrown by the operation
  propagates uncaught, on the calling thread.
- `Timeout` runs the operation on a virtual thread, so it must catch `Error` there to observe it at all — but still
  never wraps it into `Outcome`; it stores the `Error` and rethrows it unchanged on the caller's thread once the
  worker finishes. It still emits `TimeoutEvent.Failed` for observability before
  rethrowing — same rationale as `CircuitBreaker`'s permit bookkeeping below: this is event bookkeeping, not
  turning the `Error` into a business outcome.
- `CircuitBreaker` additionally must resolve any HalfOpen test-call permit an `Error` consumed (a one-shot budget
  counter, not a releasable semaphore) — it catches `Error` solely to record the call as failed before
  rethrowing, so the circuit can still transition out of HalfOpen. The same recording also applies in Closed, where
  the call enters the sliding window as a failure. This is bookkeeping, not error swallowing: the
  `Error` is never turned into an `Outcome.Failure`, and no other pattern needs an equivalent because none of them
  hold state that an unresolved call could leak.

**Rejected alternatives:** wrapping `Error` into `Outcome.Failure` like any other `Throwable` (makes `outcome()`
falsely "never throw" for conditions the JVM itself is signaling as unrecoverable, and invites callers to retry or
filter on `Error` types the same way as ordinary exceptions).

---

## Logging: SLF4J, despite the no-external-dependency principle

`resiliencia-patterns` and `resiliencia-compose` take a compile-scope dependency on `slf4j-api`, a deliberate
exception to the "zero external dependencies" rule stated for those modules (`resiliencia-core` still has zero
dependencies of any kind — it never logs). SLF4J is a facade, not a logging implementation: it adds no transitive
runtime dependency and no consumer is forced onto a specific backend (Logback, Log4j2, JUL, or nothing at all).

This supersedes an earlier, informally-assumed direction toward `java.lang.System.Logger` (JEP 264) — the built-in
JDK logging facade, which would have kept the zero-dependency principle fully intact. SLF4J was chosen instead
because it's the de facto standard in the Java ecosystem this library's consumers already live in (Spring, Quarkus,
Micronaut all default to it), and a bespoke or JDK-only logging shim isn't worth the friction of consumers having to
bridge `System.Logger` output into whatever logging stack their application already runs. The trade-off — one
compile-scope dependency in otherwise dependency-free modules — was judged smaller than that integration cost.

**Rejected alternatives:** `java.lang.System.Logger` (zero-dependency, but poor ecosystem fit — most consumers would
need to bridge it into SLF4J/Logback anyway, just from the other direction); no logging at all in `patterns`/
`compose` (unacceptable — an ordering warning that `Policy` only kept in `warnings()` would go unnoticed, see
`compose/policy.md`).

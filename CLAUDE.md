# CLAUDE.md — resiliencia: Java 21 Resilience Library

## Overview

**resiliencia** is a modular resilience patterns library for Java 21+. This file guides Claude Code when working in
this repository. Follow these conventions consistently. Do not refactor existing code or suggest architectural
changes unless explicitly requested.

**Source of truth for behavior and design decisions:** `docs/architecture/*.md`, grouped in a subfolder per module
(one file per concept — `docs/architecture/core/core.md`;
`docs/architecture/patterns/{retry,timeout,circuit-breaker,bulkhead,rate-limiter}.md`;
`docs/architecture/compose/policy.md`) and `docs/architecture/ARCHITECTURE.md` (cross-cutting decisions: virtual
threads, module system, jcstress, module strategy, no global registry). Both are living documents — if this file and
a spec ever disagree, the spec wins. The project is on a early stage so this can be changed if there is a better
approach.

### Handling spec gaps

If you hit a case a spec doesn't cover, **stop and ask** — don't guess or invent behavior. Ask a specific,
option-driven question (e.g. "Should `withMaxAttempts(0)` throw at construction or at first call?") rather than an
open-ended one. Do not proceed with an assumption on unresolved design questions.

---

## Language & Runtime

- **Java 21** (LTS minimum) — use features available in Java 21; do not assume preview features are enabled
- Use `var` where it improves readability without losing type clarity
- Use **records** for closed value objects that will not grow; patterns, configurations and events are final classes
- Use **sealed classes/interfaces** to model closed hierarchies (e.g., `Outcome<T>`, `CircuitState`, event types)
- Use **pattern matching** (`instanceof`, `switch` expressions) where appropriate
- Use **text blocks** for multiline strings (SQL, JSON, templates)
- Avoid deprecated APIs; do not use raw types

---

## Build

- Build tool: **Maven** (multi-module project)
- Always verify code compiles before considering a task done:
  ```bash
  mvn compile
  ```
- Run tests to confirm nothing is broken:
  ```bash
  mvn test
  ```
- Run stress tests before releases (concurrency correctness):
  ```bash
  mvn -pl resiliencia-stress -am package -DskipTests
  # In resiliencia-stress/
  java -jar target/resiliencia-stress-*-shaded.jar
  ```
- **Do not introduce external dependencies** in `resiliencia-core`, `resiliencia-patterns`, or `resiliencia-compose`.
  **Accepted exception:** `slf4j-api` (compile-scope) in `resiliencia-patterns` and `resiliencia-compose`, since
  SLF4J-based logging is mandated project-wide (see "Logging" below) and a bespoke no-dependency logging shim isn't
  worth the churn. `resiliencia-core` still has zero dependencies of any kind.
- Integration modules (Spring, Quarkus, Micrometer, OpenTelemetry) may have dependencies, but always get explicit
  approval before adding any.

---

## Architecture: Multi-Module Resilience Library

**resiliencia** is a multi-module Maven project organized by concerns, not layers. Each Maven module has its own
`module-info.java` enforcing encapsulation at compile time. Full rationale for all of the below lives in
`docs/architecture/ARCHITECTURE.md`.

### Module structure

```
resiliencia/
├── resiliencia-core/              ← Base types, SPI, sealed interfaces (no external deps)
├── resiliencia-patterns/          ← Retry, Timeout, CircuitBreaker, Bulkhead, RateLimiter (no external deps)
├── resiliencia-compose/           ← Policy: fluent pattern composition (no external deps)
├── resiliencia-metrics/           ← Metrics abstraction (no Micrometer or OTel dependency)
├── resiliencia-micrometer/        ← Micrometer integration
├── resiliencia-opentelemetry/     ← OpenTelemetry integration
├── resiliencia-spring/            ← Spring Boot starter (auto-config + AOP)
├── resiliencia-quarkus/           ← Quarkus extension
├── resiliencia-micronaut/         ← Micronaut integration
├── resiliencia-test/              ← Test helpers (Fake*, ManualClock, Assertions)
├── resiliencia-stress/            ← jcstress concurrency tests (not published)
└── resiliencia-examples/          ← Usage examples (not published)
```

### Design principles

**1. Virtual threads as the foundation (not optional)**

- **Timeouts** are real, via virtual thread interruption — not `ScheduledExecutorService` polling
- **Bulkhead** uses semaphores — blocking a virtual thread is cheap
- **Composition (`Policy`)** uses plain virtual-thread interruption for cancellation today, **not** structured
  concurrency (it was still preview in Java 21). Do not introduce structured concurrency into `resiliencia-core`,
  `resiliencia-patterns`, or `resiliencia-compose`.
- No `ExecutorService` with platform threads in core modules

**2. Sealed interfaces for domain types**

Patterns use sealed interfaces to model closed hierarchies (`Outcome<T>` with Success/Failure,
`CircuitState` with Closed/Open/HalfOpen). Users cannot extend them; the library controls all valid subtypes,
enabling exhaustive pattern matching and preventing invalid states.

**3. Configuration separated from state**

Each pattern has an immutable `XConfig`, refined with `withX` methods, and an instance created once with `of(name,
config)` that holds the state and the event subscribers. Instances are thread-safe and injectable into containers
(Spring, Quarkus).

**4. Event-driven observability**

Patterns emit typed events (sealed event interfaces per pattern). Metrics and logging consume these events — core
never depends on Micrometer or OTel.

**5. One failure contract**

If the operation fails, its exception reaches the caller unchanged, never wrapped. The library throws its own unchecked
exceptions, which extend `ResilientException`, only when it decides: a rejection, an expired deadline or a cancellation.
`outcome()` returns the same failure as a value.

**6. Policy order validation**

`Policy` validates the order of the whole flattened chain when it is built: an order that breaks a pattern's guarantee
throws `InvalidPolicyException`, and one that is valid but often a mistake logs a `WARN`.

Use `Resilient.patternKind()` for this kind of internal check, never `instanceof` and never the observability
`patternName(): String`. See `docs/architecture/compose/policy.md` for full rationale before touching this logic.

---

## Coding Conventions

### Naming

- Classes: `PascalCase`
- Methods, fields: `camelCase`
- Constants: `UPPER_SNAKE_CASE`
- Packages: `lowercase.dot.separated`
- Avoid abbreviations unless universally understood (`id`, `url`, `dto` are fine)

### Immutability

- Prefer `final` fields; make classes immutable when possible
- Use **records** for closed value objects
- Return defensive copies of mutable collections, or use `Collections.unmodifiableList` / `List.copyOf`

### Null handling

- Do not return `null` from public methods — use `Optional<T>` for optional return values
- Do not pass `null` as method arguments — use overloads instead
- Annotate parameters with `@NonNull` / `@Nullable` (Jakarta or JSpecify) where helpful

### Error handling

Hierarchy: `ResilientException` (base) extends `RuntimeException`, with `RejectedException`, `ResilientTimeoutException`
and `CancelledException` as subtypes. `CircuitBreakerOpenException`, `BulkheadFullException` and
`RateLimitExceededException` extend `RejectedException`. `InvalidPolicyException` extends `RuntimeException` directly.

- **Specific exceptions:** catch individual exceptions for fine-grained control
- **General catch:** use `ResilientException` to catch every decision of the library; it does not cover failures of the
  operation
- **No exceptions:** use `outcome()` instead of `call()` for functional/Result-oriented style — never throws
- **Event listening:** subscribe to pattern events for observability, even if you don't catch exceptions
- Never swallow exceptions silently; always handle explicitly, log, or rethrow

### Collections & Streams

- Prefer `List.of()`, `Map.of()`, `Set.of()` for immutable collections
- Use Streams for transformations; avoid complex nested Streams that hurt readability
- Terminate streams — never store or reuse a `Stream<T>` reference

### Logging

- Use **SLF4J** (`LoggerFactory.getLogger(Foo.class)`) — never `System.out` or `java.util.logging`
- Use parameterized messages: `log.debug("Order {} created", orderId)` — never string concatenation
- Log at appropriate levels: `DEBUG` internals, `INFO` business events, `WARN` recoverable issues, `ERROR` failures

### Comments

- Never point a comment at another file — no `// see docs/architecture/...md`, no `// see FooClass.java`, no
  `// mirrors Bar.baz()`. A reader with the file open shouldn't have to go open something else to get the "why."
  State the rationale inline, briefly, or don't state it at all.
- `{@link}`/`{@code}` Javadoc references to another symbol in the same module are fine (they're navigable and
  compiler-checked) — the rule is about prose pointers to file paths or other source files, not about Javadoc
  cross-references.
- If a design decision is genuinely too long to state briefly in code, it belongs in
  `docs/architecture/**/*.md` on its own, written to stand alone — not paired with a pointer comment in the code.
  The doc and the code should each make sense without the other.

---

## Unit Tests

Add unit tests whenever creating or modifying non-trivial logic. Tests live next to production code under
`src/test/java`, mirroring the same package structure.

### Framework

- **JUnit 5** (`@Test`, `@ParameterizedTest`, `@BeforeEach`)
- **Mockito** for mocking dependencies
- **AssertJ** for fluent assertions (preferred over plain JUnit assertions)

### Test naming

```java
@Test
void should_returnEmptyOptional_when_orderDoesNotExist() { ... }
// Pattern: should_<expected>_when_<condition>
```

### Structure (AAA)

```java
@Test
void should_calculateTotal_when_discountApplied() {
    // Arrange
    var order = Order.of(List.of(item("BOOK", 50_00), item("PEN", 5_00)));
    var discount = Discount.percentage(10);

    // Act
    var total = order.applyDiscount(discount).total();

    // Assert
    assertThat(total).isEqualTo(Money.of(49_50, Currency.EUR));
}
```

### What to test

- Domain logic and value objects — always, no mocks needed
- Application services — mock ports/repositories
- Do **not** unit test infrastructure adapters (persistence, HTTP); those need integration tests

### Coverage guidance

- Domain layer: aim for high coverage (>80%)
- Application layer: cover main flows and error paths
- Skip boilerplate (getters, records, simple constructors)

### Stress tests

- Located in `resiliencia-stress/` (separate module), uses **jcstress**
- Run before each release — verify CircuitBreaker, Bulkhead, RateLimiter are thread-safe under contention
- Not published to Maven Central; CI runs them only on PRs to main touching core, patterns or stress
- At most 4 actors per test: jcstress silently skips tests with more actors than the runner has CPUs

---

## Module Responsibilities

### resiliencia-core
Foundation: `Resilient` (call, run, callAsync, outcome), sealed `Outcome<T>`, exception hierarchy, `PatternKind`,
SPI (`Clock`, events), internal utilities. **Zero external dependencies. Never add any.**

### resiliencia-patterns
The 5 resilience patterns — Retry, Timeout, CircuitBreaker, Bulkhead, RateLimiter. Each implements `Resilient`, emits
sealed event types, thread-safe and reusable. **Zero external dependencies beyond the accepted `slf4j-api` exception
above. Never add any other.**

### resiliencia-compose
`Policy`: fluent pattern composition with explicit, validated order (see Design Principle 6 above).
**Zero external dependencies beyond the accepted `slf4j-api` exception above. Never add any other.**

### resiliencia-metrics
`ResilienceMetrics`, which maps patterns to metrics once, and the `MetricSink` interface (count, time, gauge) that each
backend implements. **No metrics-library dependencies.** Other modules depend on this.

### resiliencia-micrometer, resiliencia-opentelemetry
Implement `MetricSink` over Micrometer `MeterRegistry` or OpenTelemetry SDK. May have external dependencies.

### resiliencia-spring, resiliencia-quarkus, resiliencia-micronaut
Framework integrations: auto-configuration, AOP annotations (`@Retry`, `@CircuitBreaker`), injectable beans.

### resiliencia-test
Test helpers for library users: `Fake*` implementations, `ManualClock`, `ResilienciaAssertions` (AssertJ).

### resiliencia-stress
jcstress concurrency tests. Not published. Run before releases.

---

## What Claude Should and Should Not Do

### Do

- Follow existing code style and patterns in the file being edited
- Compile code mentally before writing — ensure imports are correct and types match
- Add unit tests when creating new core or pattern logic
- Use Java 21 language features where they make code clearer (var, records, sealed, pattern matching)
- Respect module boundaries enforced by `module-info.java` — never import `internal/` packages from other modules
- Use fluent, immutable "wither" methods for pattern configuration
- Use sealed interfaces for closed hierarchies and event types
- Use virtual threads for concurrency in core modules
- Emit events from patterns for observability
- Add high test coverage for domain logic (aim for >80%)
- Keep lines at most 120 characters where possible
- Stop and ask a specific, option-driven question when a spec doesn't cover the case at hand

### Do not

- **Create git commits without explicit user request.** Only commit when the user explicitly asks. Staging changes is
  OK, but commits require authorization.
- Refactor, rename, or restructure existing code unless explicitly asked
- Add external dependencies to `resiliencia-core`, `resiliencia-patterns`, or `resiliencia-compose` without explicit
  approval — including to the accepted `slf4j-api` exception itself; that one dependency is fixed, not a precedent for
  adding others
- Add external dependencies to other modules without approval
- Generate placeholder or `TODO` implementations and present them as done
- Use `System.out.println` in production code
- Use `@SuppressWarnings("unchecked")` without a comment explaining why
- Invent APIs or methods that don't exist in the JDK or declared dependencies
- Import `internal/` packages — these are not exported by the module system
- Define checked exceptions in the library — its own exceptions must extend `RuntimeException`
- Use `ExecutorService` with platform threads in core modules
- Use structured concurrency in `resiliencia-core`, `resiliencia-patterns`, or `resiliencia-compose`
- Depend on Micrometer or other observability libraries in core modules — use events instead
- Silently reorder a user-supplied `Policy` pattern chain

---

## Response Language

All responses and all generated code, comments, and documentation must be in **English**.

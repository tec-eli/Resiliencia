# Resiliencia

![resiliencia](docs/assets/resiliencia-banner.png)

> Engineered to endure.
>
> **Resilience patterns for Java 21, built on virtual threads.**

[![License](https://badgen.net/badge/license/Apache%202.0/blue)](https://opensource.org/licenses/Apache-2.0)
[![Java](https://badgen.net/badge/java/21%2B/orange)](https://openjdk.org/projects/jdk/21/)
[![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-core?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-core)
[![Build & Test](https://github.com/tec-eli/resiliencia/actions/workflows/build.yml/badge.svg)](https://github.com/tec-eli/resiliencia/actions/workflows/build.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=tec-eli_Resiliencia&metric=alert_status&token=18f4fe092678f4960cd01cfd2b44f5abc314b620)](https://sonarcloud.io/summary/new_code?id=tec-eli_Resiliencia)
[![Trivy Vulnerability Scan](https://github.com/tec-eli/resiliencia/actions/workflows/security-scan.yml/badge.svg)](https://github.com/tec-eli/resiliencia/actions/workflows/security-scan.yml)
[![OSS Index Dependency Scan](https://github.com/tec-eli/resiliencia/actions/workflows/ossindex.yml/badge.svg)](https://github.com/tec-eli/resiliencia/actions/workflows/ossindex.yml)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/tec-eli/Resiliencia/badge)](https://scorecard.dev/viewer/?uri=github.com/tec-eli/Resiliencia)
[![CodeQL](https://github.com/tec-eli/resiliencia/actions/workflows/codeql.yml/badge.svg)](https://github.com/tec-eli/resiliencia/actions/workflows/codeql.yml)
[![Static Analysis](https://github.com/tec-eli/resiliencia/actions/workflows/quality.yml/badge.svg)](https://github.com/tec-eli/resiliencia/actions/workflows/quality.yml)


[![Quality gate](https://sonarcloud.io/api/project_badges/quality_gate?project=tec-eli_Resiliencia&token=18f4fe092678f4960cd01cfd2b44f5abc314b620)](https://sonarcloud.io/summary/new_code?id=tec-eli_Resiliencia)

**[Website & API docs →](https://tec-eli.github.io/Resiliencia/)**

**Resiliencia** brings Retry, Timeout, CircuitBreaker, Bulkhead, and RateLimiter to Java 21, built on virtual threads
instead of thread pools and scheduler tricks — a timeout is a real interrupt, not a poll loop. Patterns compose into
an explicit `Policy` chain, and that chain is checked when you build it: put a `Bulkhead` around a `Timeout` and
construction throws `InvalidPolicyException` instead of quietly letting more calls through than the limit in
production. The Java Module System is enforced from the first commit, and the API leans on sealed interfaces,
records, and pattern matching throughout.

---

## Quick start

```xml
<dependency>
    <groupId>io.github.tec-eli</groupId>
    <artifactId>resiliencia-patterns</artifactId>
    <version>1.0.0-beta.2</version>
</dependency>
<dependency>
    <groupId>io.github.tec-eli</groupId>
    <artifactId>resiliencia-compose</artifactId>
    <version>1.0.0-beta.2</version>
</dependency>
```

`resiliencia-patterns` is enough to use a pattern on its own. `resiliencia-compose` adds `Policy`, to combine them.

### Single pattern

```java
var retry = Retry.of("api-fetch-retry", RetryConfig.defaults()
    .withMaxAttempts(3)
    .withInitialDelay(Duration.ofMillis(500)));

String result = retry.call(() -> api.fetch());

// For an operation that returns nothing
retry.run(() -> mail.send(message));
```

If the operation fails, `call` throws its exception unchanged, and declares it when it is a checked one. The library
throws an exception of its own, a `ResilientException`, only when it decides: a rejection, an expired timeout or a
cancellation.

The default `shouldRetry` retries `IOException` and `UncheckedIOException`.

### Composed policy

```java
var policy = Policy.compose(retry)
                   .and(circuitBreaker)
                   .and(timeout);

// Blocking
String result = policy.call(() -> api.fetch());

// Async
CompletableFuture<String> future = policy.callAsync(() -> api.fetch());

// No exceptions — returns a typed result
Outcome<String> outcome = policy.outcome(() -> api.fetch());

switch (outcome) {
    case Success<String>(var value) -> System.out.println(value);
    case Failure<String>(ResilientTimeoutException e) -> System.out.println("Timed out");
    case Failure<String>(var cause) -> System.out.println("Error: " + cause.getMessage());
}
```

A `Failure` carries exactly what `call` would have thrown. By default `Retry` does not retry timeouts; to retry them, include
`ResilientTimeoutException` in `withShouldRetry`.

---

## Modules

Published artifacts under `io.github.tec-eli`. `resiliencia-spring`, `resiliencia-quarkus`, and
`resiliencia-micronaut` are not yet published to Maven Central.

| Module                      | Maven Central                                                                                                                                                                                                        | Description                                       |
|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------|
| `resiliencia-core`           | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-core?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-core)                   | Base types, SPI, exception hierarchy              |
| `resiliencia-patterns`       | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-patterns?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-patterns)           | Retry, Timeout, CircuitBreaker, Bulkhead, RateLimiter |
| `resiliencia-compose`        | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-compose?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-compose)             | Fluent `Policy` composition                       |
| `resiliencia-metrics`        | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-metrics?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-metrics)             | Backend-neutral metrics abstraction               |
| `resiliencia-micrometer`     | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-micrometer?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-micrometer)       | Micrometer integration                            |
| `resiliencia-opentelemetry`  | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-opentelemetry?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-opentelemetry) | OpenTelemetry integration                         |
| `resiliencia-test`           | [![Maven Central](https://badgen.net/maven/v/maven-central/io.github.tec-eli/resiliencia-test?label=maven%20central)](https://central.sonatype.com/artifact/io.github.tec-eli/resiliencia-test)                   | Test helpers: `Fake*`, `ManualClock`, assertions  |

---

## Patterns

| Pattern        | Description                                       |
|----------------|----------------------------------------------------|
| Retry          | Retries with configurable backoff                 |
| Timeout        | Real cancellation via virtual thread interruption |
| CircuitBreaker | Closed / Open / HalfOpen state machine            |
| Bulkhead       | Concurrency limiter via semaphore                 |
| RateLimiter    | Call frequency limiter                            |

All five live in `resiliencia-patterns`, extend the same `Resilient` class, and work standalone — no need to
compose them to use one.

---

## Composition

`Policy` (in `resiliencia-compose`) chains multiple patterns into a single execution path, in an order you declare
explicitly — outermost to innermost, wrapping the call at the center. It isn't a sixth pattern; it's how the other
five combine.

That order is meaningful, so `Policy` validates it as the chain is built. Some orderings have no legitimate use case
— a `Bulkhead` wrapping a `Timeout` would release its permit while the operation may still be running — and
are rejected at construction with `InvalidPolicyException`. Others are valid but non-default, and only logged as a
`WARN`.

---

## Metrics

`resiliencia-metrics` maps every pattern to counters, timers and gauges, without depending on any metrics library.
`ResilienceMetrics` does the mapping once and writes to a `MetricSink`, which each backend implements:
`resiliencia-micrometer` and `resiliencia-opentelemetry`. Without metrics there is nothing to configure.

```java
var metrics = new ResilienceMetrics(new MicrometerMetricSink(meterRegistry));
metrics.bind(circuitBreaker);
metrics.bind(retry);
```

---

## Micrometer

`MicrometerMetricSink` records in a Micrometer `MeterRegistry`, with the `name` of the pattern instance as a tag. Its
timers never opt into percentile histograms or SLO buckets. `OpenTelemetryMetricSink` does the same for the
OpenTelemetry API.

---

## Design principles

- **Java 21 is the baseline.** No compatibility shims, no legacy paths.
- **Virtual threads are not optional.** `Timeout` and `callAsync` run the operation on a new virtual thread. The rest runs
  on the thread that makes the call, and blocks it while waiting, which is cheap if it is a virtual one.
- **Immutable configuration.** Pattern objects are created once and reused safely across threads.
- **No global registry.** No hidden singletons. You own your instances.
- **Your exceptions, unchanged.** A failure of the operation is never wrapped. The library's own exceptions are all
  unchecked.
- **Minimal dependencies.** None in `resiliencia-core`; only `slf4j-api`, for logging, in `resiliencia-patterns` and
  `resiliencia-compose`.

---

## Requirements

- Java 21 or higher
- Maven 3.9+

---

## License

Apache 2.0 — see [LICENSE](LICENSE.md).

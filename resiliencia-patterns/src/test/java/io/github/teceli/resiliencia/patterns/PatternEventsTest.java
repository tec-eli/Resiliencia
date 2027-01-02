package io.github.teceli.resiliencia.patterns;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadEvent;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreakerEvent;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterConfig;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterEvent;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.retry.RetryEvent;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class PatternEventsTest {

    private final List<ResilienceEvent> events = new CopyOnWriteArrayList<>();

    @ParameterizedTest
    @ValueSource(classes = {RetryEvent.class, TimeoutEvent.class, CircuitBreakerEvent.class, BulkheadEvent.class,
        RateLimiterEvent.class})
    void should_haveOnlyFinalEventsThatUsersCannotCreate_when_patternIsBuiltIn(Class<?> eventType) {
        assertThat(eventType.isSealed()).isTrue();
        assertThat(eventType.getPermittedSubclasses()).isNotEmpty().allSatisfy(event -> {
            assertThat(event).isFinal();
            assertThat(event.isRecord()).isFalse();
            assertThat(event.getDeclaredConstructors())
                    .allMatch(constructor -> !Modifier.isPublic(constructor.getModifiers()));
        });
    }

    @Test
    void should_nameTheInstanceAndDescribeItself_when_anyPatternEmits() {
        var failure = new IllegalStateException("down");
        var retry = Retry.of("retry-1", RetryConfig.defaults()
                .withMaxAttempts(2).withInitialDelay(Duration.ZERO).withShouldRetry(e -> true));
        var timeout = Timeout.of("timeout-1", TimeoutConfig.of(Duration.ofSeconds(30)));
        var circuitBreaker = CircuitBreaker.of("breaker-1");
        var bulkhead = Bulkhead.of("bulkhead-1", BulkheadConfig.of(1));
        var rateLimiter = RateLimiter.of("limiter-1", RateLimiterConfig.of(5, Duration.ofMinutes(1)));
        retry.events().subscribe(events::add);
        timeout.events().subscribe(events::add);
        circuitBreaker.events().subscribe(events::add);
        bulkhead.events().subscribe(events::add);
        rateLimiter.events().subscribe(events::add);

        retry.outcome(() -> circuitBreaker.call(() -> rateLimiter.call(() -> timeout.call(() -> bulkhead.call(() -> {
            throw failure;
        })))));

        assertThat(events).extracting(ResilienceEvent::name)
                .contains("retry-1", "timeout-1", "breaker-1", "bulkhead-1", "limiter-1");
        assertThat(events).allSatisfy(event -> assertThat(event.toString())
                .startsWith(event.getClass().getSimpleName() + "[timestamp=" + event.timestamp())
                .contains("name=" + event.name()));
        assertThat(events).filteredOn(RetryEvent.Exhausted.class::isInstance).singleElement()
                .isInstanceOfSatisfying(RetryEvent.Exhausted.class, exhausted -> {
                    assertThat(exhausted.attempt()).isEqualTo(2);
                    assertThat(exhausted.failure()).isSameAs(failure);
                });
    }

    @Test
    void should_throwWithoutCountingAnything_when_operationIsNull() {
        var retry = Retry.of("retry-1", RetryConfig.defaults().withShouldRetry(e -> true));
        var timeout = Timeout.of("timeout-1", TimeoutConfig.of(Duration.ofSeconds(30)));
        var circuitBreaker = CircuitBreaker.of("breaker-1", CircuitBreakerConfig.defaults().withSlidingWindowSize(1));
        var bulkhead = Bulkhead.of("bulkhead-1", BulkheadConfig.of(1));
        var rateLimiter = RateLimiter.of("limiter-1", RateLimiterConfig.of(5, Duration.ofMinutes(1)));
        retry.events().subscribe(events::add);
        timeout.events().subscribe(events::add);
        circuitBreaker.events().subscribe(events::add);
        bulkhead.events().subscribe(events::add);
        rateLimiter.events().subscribe(events::add);

        assertThat(List.of(retry, timeout, circuitBreaker, bulkhead, rateLimiter)).allSatisfy(pattern -> {
            assertThatNullPointerException().isThrownBy(() -> pattern.call(null)).withMessageContaining("operation");
            assertThatNullPointerException().isThrownBy(() -> pattern.outcome(null)).withMessageContaining("operation");
        });

        assertThat(events).isEmpty();
        assertThat(rateLimiter.remainingPermits()).isEqualTo(5);
        assertThat(circuitBreaker.state()).isInstanceOf(CircuitState.Closed.class);
    }
}

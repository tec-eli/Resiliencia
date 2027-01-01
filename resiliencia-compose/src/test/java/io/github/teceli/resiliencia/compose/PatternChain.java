package io.github.teceli.resiliencia.compose;

import io.github.teceli.resiliencia.core.api.PatternKind;
import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.core.spi.Clock;
import io.github.teceli.resiliencia.patterns.bulkhead.Bulkhead;
import io.github.teceli.resiliencia.patterns.bulkhead.BulkheadConfig;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitBreaker;
import io.github.teceli.resiliencia.patterns.circuitbreaker.CircuitState;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiter;
import io.github.teceli.resiliencia.patterns.ratelimiter.RateLimiterConfig;
import io.github.teceli.resiliencia.patterns.retry.Retry;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.patterns.timeout.Timeout;
import io.github.teceli.resiliencia.patterns.timeout.TimeoutConfig;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

final class PatternChain implements AutoCloseable {

    static final Duration LONG = Duration.ofHours(1);

    private final List<Resilient> layers;
    private final Resilient entryPoint;
    private final CountDownLatch released = new CountDownLatch(1);

    private PatternChain(List<Resilient> layers, Resilient entryPoint) {
        this.layers = layers;
        this.entryPoint = entryPoint;
    }

    record Shape(List<PatternKind> kinds, boolean policy) {

        PatternKind outermost() {
            return kinds.getFirst();
        }

        PatternKind innermost() {
            return kinds.getLast();
        }

        boolean contains(PatternKind kind) {
            return kinds.contains(kind);
        }

        PatternChain build(Settings settings) {
            var layers = kinds.stream().map(settings::create).toList();
            return new PatternChain(layers, policy ? policyOf(layers) : nested(layers));
        }

        boolean isAllowed() {
            try {
                build(Settings.healthy());
                return true;
            } catch (InvalidPolicyException e) {
                return false;
            }
        }

        private static Resilient policyOf(List<Resilient> layers) {
            var chain = Policy.compose(layers.getFirst());
            for (var layer : layers.subList(1, layers.size())) {
                chain = chain.and(layer);
            }
            return chain;
        }

        private static Resilient nested(List<Resilient> layers) {
            return layers.size() == 1 ? layers.getFirst() : new Nested(layers.getFirst(), layers.getLast());
        }

        @Override
        public String toString() {
            var chain = kinds.stream().map(PatternKind::name).collect(Collectors.joining(" > "));
            return policy ? "Policy(" + chain + ")" : chain;
        }
    }

    private static final class Nested extends Resilient {

        private final Resilient outer;
        private final Resilient inner;

        private Nested(Resilient outer, Resilient inner) {
            this.outer = outer;
            this.inner = inner;
        }

        @Override
        public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
            return outer.call(() -> inner.call(operation));
        }
    }

    record Settings(Duration timeout, Duration permitWait, Duration backoff, Runnable onBackoff) {

        static Settings healthy() {
            return new Settings(LONG, Duration.ZERO, Duration.ZERO, () -> { });
        }

        Settings withTimeout(Duration timeout) {
            return new Settings(timeout, permitWait, backoff, onBackoff);
        }

        Settings withPermitWait(Duration permitWait) {
            return new Settings(timeout, permitWait, backoff, onBackoff);
        }

        Settings withBackoff(Duration backoff) {
            return new Settings(timeout, permitWait, backoff, onBackoff);
        }

        Settings withOnBackoff(Runnable onBackoff) {
            return new Settings(timeout, permitWait, backoff, onBackoff);
        }

        private Resilient create(PatternKind kind) {
            return switch (kind) {
                case RETRY -> Retry.of("retry", RetryConfig.defaults()
                        .withInitialDelay(backoff)
                        .withClock(new HookedClock(onBackoff)));
                case TIMEOUT -> Timeout.of("timeout", TimeoutConfig.of(timeout));
                case CIRCUIT_BREAKER -> CircuitBreaker.of("circuit-breaker");
                case BULKHEAD -> Bulkhead.of("bulkhead", BulkheadConfig.of(1).withMaxWait(permitWait));
                case RATE_LIMITER -> RateLimiter.of("rate-limiter", RateLimiterConfig.of(5, LONG)
                        .withMaxWait(permitWait));
                case CUSTOM -> throw new IllegalArgumentException("not a built-in pattern");
            };
        }
    }

    private record HookedClock(Runnable onSleep) implements Clock {

        @Override
        public Instant instant() {
            return Clock.systemClock().instant();
        }

        @Override
        public long nanoTime() {
            return Clock.systemClock().nanoTime();
        }

        @Override
        public void sleep(Duration duration) throws InterruptedException {
            onSleep.run();
            Clock.systemClock().sleep(duration);
        }
    }

    Resilient entryPoint() {
        return entryPoint;
    }

    void useUpInnermost() {
        switch (layers.getLast()) {
            case CircuitBreaker circuitBreaker -> open(circuitBreaker);
            case Bulkhead bulkhead -> fill(bulkhead);
            case RateLimiter rateLimiter -> spend(rateLimiter);
            default -> throw new IllegalStateException("pattern never rejects");
        }
    }

    private static void open(CircuitBreaker circuitBreaker) {
        while (!(circuitBreaker.state() instanceof CircuitState.Open)) {
            circuitBreaker.outcome(() -> {
                throw new IllegalStateException("downstream is failing");
            });
        }
    }

    private void fill(Bulkhead bulkhead) {
        var occupied = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> bulkhead.call(() -> {
            occupied.countDown();
            awaitUninterruptibly(released);
            return null;
        }));
        awaitUninterruptibly(occupied);
    }

    private static void spend(RateLimiter rateLimiter) {
        for (int permit = 0; permit < rateLimiter.config().limit(); permit++) {
            rateLimiter.outcome(() -> null);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException("the test thread must not be interrupted here", e);
        }
    }

    @Override
    public void close() {
        released.countDown();
    }

    static List<Shape> allShapes() {
        var builtIn = List.of(PatternKind.RETRY, PatternKind.TIMEOUT, PatternKind.CIRCUIT_BREAKER,
                PatternKind.BULKHEAD, PatternKind.RATE_LIMITER);
        var chains = new ArrayList<List<PatternKind>>();
        for (var outer : builtIn) {
            chains.add(List.of(outer));
            for (var inner : builtIn) {
                chains.add(List.of(outer, inner));
            }
        }
        var shapes = new ArrayList<Shape>();
        for (var chain : chains) {
            shapes.add(new Shape(chain, false));
            shapes.add(new Shape(chain, true));
        }
        return shapes.stream().filter(Shape::isAllowed).toList();
    }
}

package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.core.spi.Subscription;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class EventEmitterTest {

    private static final TestEvent EVENT = new TestEvent("first");

    private final EventEmitter<TestEvent> emitter = new EventEmitter<>(LoggerFactory.getLogger(EventEmitterTest.class));

    @Test
    void should_deliverInSubscriptionOrder_when_eventEmitted() {
        var received = new ArrayList<String>();
        emitter.subscribe(event -> received.add("first"));
        emitter.subscribe(event -> received.add("second"));
        emitter.subscribe(event -> received.add("third"));

        emitter.emit(EVENT);

        assertThat(received).containsExactly("first", "second", "third");
    }

    @Test
    void should_stopDelivering_when_subscriptionClosed() {
        var received = new ArrayList<TestEvent>();
        var subscription = emitter.subscribe(received::add);
        emitter.emit(EVENT);

        subscription.close();
        subscription.close();
        emitter.emit(new TestEvent("second"));

        assertThat(received).containsExactly(EVENT);
    }

    @Test
    void should_removeOnlyOneSubscription_when_sameListenerSubscribedTwice() {
        var deliveries = new AtomicInteger();
        Consumer<TestEvent> listener = event -> deliveries.incrementAndGet();
        var first = emitter.subscribe(listener);
        emitter.subscribe(listener);
        emitter.emit(EVENT);
        assertThat(deliveries).hasValue(2);

        first.close();
        first.close();
        emitter.emit(EVENT);

        assertThat(deliveries).hasValue(3);
    }

    @Test
    void should_deliverToTheOthers_when_oneListenerThrowsException() {
        var received = new ArrayList<TestEvent>();
        emitter.subscribe(event -> {
            throw new IllegalStateException("broken listener");
        });
        emitter.subscribe(received::add);

        emitter.emit(EVENT);

        assertThat(received).containsExactly(EVENT);
    }

    @Test
    void should_notLogTheContentOfTheEvent_when_listenerThrowsException() {
        emitter.subscribe(event -> {
            throw new IllegalStateException("broken listener");
        });
        var original = System.err;
        var log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));
        try {
            emitter.emit(new TestEvent("card 4111"));
        } finally {
            System.setErr(original);
        }

        assertThat(log.toString(StandardCharsets.UTF_8))
                .contains("Listener threw while handling TestEvent of 'test'", "broken listener")
                .doesNotContain("4111");
    }

    @Test
    void should_propagateError_when_listenerThrowsError() {
        emitter.subscribe(event -> {
            throw new AssertionError("fatal");
        });

        assertThatExceptionOfType(AssertionError.class).isThrownBy(() -> emitter.emit(EVENT));
    }

    @Test
    void should_allowClosingFromTheListener_when_eventIsBeingDelivered() {
        var received = new ArrayList<TestEvent>();
        var subscription = new AtomicReference<Subscription>();
        subscription.set(emitter.subscribe(event -> {
            received.add(event);
            subscription.get().close();
        }));

        emitter.emit(EVENT);
        emitter.emit(EVENT);

        assertThat(received).containsExactly(EVENT);
    }

    @Test
    void should_keepDeliveringToExistingListener_when_othersSubscribeAndCloseConcurrently()
            throws InterruptedException {
        var deliveries = new AtomicInteger();
        emitter.subscribe(event -> deliveries.incrementAndGet());
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 4; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                for (int j = 0; j < 1_000; j++) {
                    emitter.subscribe(event -> { }).close();
                }
            }));
            threads.add(Thread.ofVirtual().start(() -> {
                for (int j = 0; j < 1_000; j++) {
                    emitter.emit(EVENT);
                }
            }));
        }

        for (var thread : threads) {
            thread.join();
        }

        assertThat(deliveries).hasValue(4_000);
    }

    @Test
    void should_throwNullPointerException_when_listenerIsNull() {
        assertThatNullPointerException().isThrownBy(() -> emitter.subscribe(null));
    }

    private record TestEvent(String patternName) implements ResilienceEvent {
        @Override
        public String name() {
            return "test";
        }


        @Override
        public Instant timestamp() {
            return Instant.EPOCH;
        }
    }
}

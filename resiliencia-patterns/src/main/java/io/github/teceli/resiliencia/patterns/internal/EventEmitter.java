package io.github.teceli.resiliencia.patterns.internal;

import io.github.teceli.resiliencia.core.spi.EventStream;
import io.github.teceli.resiliencia.core.spi.ResilienceEvent;
import io.github.teceli.resiliencia.core.spi.Subscription;
import org.slf4j.Logger;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Delivers the events of one pattern instance to its listeners, in the order they subscribed.
 *
 * @param <E> the type of the events
 */
public final class EventEmitter<E extends ResilienceEvent> implements EventStream<E> {

    private final Logger log;
    private final List<Registration<E>> registrations = new CopyOnWriteArrayList<>();

    /**
     * @param log where failures of the listeners are logged
     */
    public EventEmitter(Logger log) {
        this.log = Objects.requireNonNull(log, "log must not be null");
    }

    @Override
    public Subscription subscribe(Consumer<? super E> listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        var registration = new Registration<>(listener, registrations);
        registrations.add(registration);
        return registration;
    }

    /**
     * Deliver the event. Listener exceptions are logged, not thrown: a bad listener must not affect
     * the outcome of the call.
     */
    public void emit(E event) {
        for (var registration : registrations) {
            try {
                registration.listener.accept(event);
            } catch (Exception ex) {
                // Never the event itself: it has the message of the operation's exception, which can contain
                // personal data or line breaks that forge log entries.
                log.warn("Listener threw while handling {} of '{}'", event.getClass().getSimpleName(), event.name(),
                        ex);
            }
        }
    }

    /** A class rather than a record: equality by identity keeps two subscriptions of one listener apart. */
    private static final class Registration<E> implements Subscription {

        private final Consumer<? super E> listener;
        private final List<Registration<E>> registrations;

        private Registration(Consumer<? super E> listener, List<Registration<E>> registrations) {
            this.listener = listener;
            this.registrations = registrations;
        }

        @Override
        public void close() {
            registrations.remove(this);
        }
    }
}

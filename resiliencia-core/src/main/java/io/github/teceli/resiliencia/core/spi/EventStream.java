package io.github.teceli.resiliencia.core.spi;

import java.util.function.Consumer;

/**
 * The events of one pattern instance. Listeners can be added and removed at any time, from any
 * thread, also while calls are running.
 *
 * @param <E> the type of the events
 */
public interface EventStream<E extends ResilienceEvent> {

    /**
     * Start receiving events. The listener runs on the thread that emits the event, so a slow
     * listener slows down the call. If it throws an {@code Exception}, that is logged and ignored:
     * it affects neither the call nor the other listeners.
     *
     * <p>Subscribing the same listener twice delivers each event twice.
     *
     * @return the subscription, whose {@code close()} stops the delivery
     */
    Subscription subscribe(Consumer<? super E> listener);
}

package io.github.teceli.resiliencia.test;

import io.github.teceli.resiliencia.core.spi.ResilienceEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Records every event it receives, in arrival order, for assertion in tests. Subscribe it with
 * {@code pattern.events().subscribe(listener)}, to as many patterns as needed. Thread-safe: patterns may
 * emit from any calling thread.
 */
public final class CapturingListener implements Consumer<ResilienceEvent> {

    private final List<ResilienceEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void accept(ResilienceEvent event) {
        events.add(event);
    }

    /** All events received so far, in arrival order. Snapshot — does not reflect later events. */
    public List<ResilienceEvent> events() {
        return List.copyOf(events);
    }

    /** Events received so far, narrowed to a specific event type. */
    public <T extends ResilienceEvent> List<T> eventsOfType(Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    /**
     * How many events were received so far.
     */
    public int count() {
        return events.size();
    }
}

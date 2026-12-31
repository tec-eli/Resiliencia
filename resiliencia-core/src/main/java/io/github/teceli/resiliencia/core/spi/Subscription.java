package io.github.teceli.resiliencia.core.spi;

/**
 * A listener registered for the events of a pattern.
 */
public interface Subscription extends AutoCloseable {

    /**
     * Stop receiving events. Other subscriptions are not affected, not even those of the same
     * listener. An event that is being delivered on another thread can still arrive. Closing twice
     * has no effect.
     */
    @Override
    void close();
}

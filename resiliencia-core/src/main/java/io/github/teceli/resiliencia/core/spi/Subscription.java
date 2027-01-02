package io.github.teceli.resiliencia.core.spi;

/**
 * Something that stays connected to a pattern until it is closed, such as a listener of its events.
 */
public interface Subscription extends AutoCloseable {

    /**
     * Disconnect it, so it receives nothing more. Other subscriptions are not affected, not even those
     * of the same listener. An event that is being delivered on another thread can still arrive.
     * Closing twice has no effect.
     */
    @Override
    void close();
}

package io.github.teceli.resiliencia.core.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResilientRunTest {

    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> sent = new ArrayList<>();

    @Test
    void should_runTheOperationThroughThePattern_when_itReturnsNothing() {
        counting().run(() -> send("hello"));

        assertThat(sent).containsExactly("hello");
        assertThat(calls).hasValue(1);
    }

    @Test
    void should_acceptAMethodReference_when_itReturnsNothing() {
        counting().run(sent::clear);

        assertThat(calls).hasValue(1);
    }

    @Test
    void should_throwTheSameCheckedException_when_operationFails() {
        var failure = new IOException("boom");

        assertThatThrownBy(() -> runFailing(failure)).isSameAs(failure);
    }

    @Test
    void should_throwBeforeThePatternRuns_when_operationIsNull() {
        assertThatNullPointerException().isThrownBy(() -> counting().run(null));

        assertThat(calls).hasValue(0);
    }

    private void runFailing(IOException failure) throws IOException {
        counting().run(() -> {
            throw failure;
        });
    }

    private void send(String message) {
        sent.add(message);
    }

    private Resilient counting() {
        return new Resilient() {
            @Override
            public <T, X extends Exception> T call(Operation<T, X> operation) throws X {
                calls.incrementAndGet();
                return operation.execute();
            }
        };
    }
}

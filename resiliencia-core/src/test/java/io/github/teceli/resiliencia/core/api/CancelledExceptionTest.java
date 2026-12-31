package io.github.teceli.resiliencia.core.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CancelledExceptionTest {

    @Test
    void should_haveNoCause_when_operationHadNotFailed() {
        var cancelled = new CancelledException("cancelled");

        assertThat(cancelled).hasMessage("cancelled").hasNoCause().isInstanceOf(ResilientException.class);
    }

    @Test
    void should_keepOperationFailureAsCause_when_operationFailed() {
        var failure = new IllegalStateException("boom");

        var cancelled = new CancelledException("cancelled", failure);

        assertThat(cancelled).hasMessage("cancelled").hasCause(failure);
    }
}

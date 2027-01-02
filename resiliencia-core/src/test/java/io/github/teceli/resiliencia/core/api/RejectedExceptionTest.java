package io.github.teceli.resiliencia.core.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class RejectedExceptionTest {

    @Test
    void should_exposeNameAndMessage_when_customPatternRejects() {
        var rejection = new CustomRejection("orders", "orders is closed");

        assertThat(rejection.name()).isEqualTo("orders");
        assertThat(rejection).hasMessage("orders is closed").isInstanceOf(ResilientException.class);
    }

    @Test
    void should_throwNullPointerException_when_nameIsNull() {
        assertThatNullPointerException().isThrownBy(() -> new CustomRejection(null, "message"));
    }

    private static final class CustomRejection extends RejectedException {

        private CustomRejection(String name, String message) {
            super(name, message);
        }
    }
}

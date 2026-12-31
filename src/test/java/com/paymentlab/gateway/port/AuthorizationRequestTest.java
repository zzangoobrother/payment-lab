package com.paymentlab.gateway.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AuthorizationRequestTest {

    @Test
    void toStringMasksAuthToken() {
        AuthorizationRequest request = new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1",
                Instant.parse("2026-12-18T00:00:00Z"), Channel.ONLINE);

        assertThat(request.toString())
                .doesNotContain("mock-token-1")
                .contains("****")
                .contains("2026-12-18T00:00:00Z")
                .contains("channel=ONLINE");
    }

    @Test
    void channelIsRequired() {
        assertThatThrownBy(() -> new AuthorizationRequest("A", "r-1", Money.won(1000), "t", Instant.EPOCH, null))
                .isInstanceOf(NullPointerException.class);
    }
}

package com.paymentlab.gateway.port;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.shared.money.Money;
import org.junit.jupiter.api.Test;

class AuthorizationRequestTest {

    @Test
    void toStringMasksAuthToken() {
        AuthorizationRequest request = new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1");

        assertThat(request.toString())
                .doesNotContain("mock-token-1")
                .contains("****");
    }
}

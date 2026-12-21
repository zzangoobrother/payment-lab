package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;

/** DEAD 주소 사전 점검이 거부는 통과시키고 연결 가능한 포트는 명확한 메시지로 막는지 검증한다. */
class DeadGatewayTest {

    @Test
    void passesWhenConnectionIsRefused() {
        assertThatCode(() -> DeadGateway.verifyRefused(DeadGateway.closedPort())).doesNotThrowAnyException();
    }

    @Test
    void failsClearlyWhenSomethingListens() throws IOException {
        try (ServerSocket listening = new ServerSocket(0)) {
            assertThatThrownBy(() -> DeadGateway.verifyRefused(listening.getLocalPort()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("연결이 받아들여졌습니다");
        }
    }
}

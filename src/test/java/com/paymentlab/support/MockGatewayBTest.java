package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Mock 결제사 B가 A와 분리된 별도 결제사로 동작하는지 확인한다. */
class MockGatewayBTest extends IntegrationTest {

    @Test
    void mockBIsSeparateProviderWithOwnRecords() {
        int status = mockGatewayB.authorizeStatus("req-b-1", 1000, "token", testTime.now());
        assertThat(status).isEqualTo(200);
        assertThat(mockGatewayB.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isZero(); // A와 기록을 공유하지 않는다
    }

    @Test
    void bothMocksAreResetBetweenTests() {
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }
}

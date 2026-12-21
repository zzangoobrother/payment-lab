package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** Mock 결제사 B가 A와 분리된 별도 결제사로 동작하는지 확인한다. */
class MockGatewayBTest extends IntegrationTest {

    @Test
    void mockBIsSeparateProviderWithOwnRecords() throws SQLException {
        int status = mockGatewayB.authorizeStatus("req-b-1", 1000, "token", testTime.now());
        assertThat(status).isEqualTo(200);
        assertThat(mockGatewayB.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isZero(); // A와 기록을 공유하지 않는다

        // 호출 수는 프로세스별 카운터이므로, DB 집계로도 승인 기록이 B에만 있음을 확인한다
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isZero();

        // 같은 requestId를 다른 금액으로 A에 보내도 충돌하지 않고 독립 승인된다(같은 DB였다면 409)
        assertThat(mockGateway.authorizeStatus("req-b-1", 2000, "token", testTime.now())).isEqualTo(200);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);

        // B의 외부 거래 ID는 결제사 ID를 접두사로 갖는다
        try (Connection connection = mockDbConnection("mockpg_b");
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT ext_tx_id FROM mock_authorization WHERE request_id = 'req-b-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("B-");
        }
    }

    @Test
    void commonCleanUpResetsBothMocks() {
        mockGateway.authorizeStatus("req-a-1", 1000, "token", testTime.now());
        mockGatewayB.authorizeStatus("req-b-1", 1000, "token", testTime.now());
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);

        cleanUp(); // 테스트 간 공통 초기화를 직접 실행한다

        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGateway.stats().approvedCount()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
    }
}

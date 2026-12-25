package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 정산 테스트 지원 코드가 실제 Mock·DB와 맞는지 확인한다. */
class SettlementSupportTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DATE = LocalDate.parse("2026-12-16");

    @Test
    void mockClientSubmitsAcquisitionAndDownloadsFile() throws SQLException {
        mockGateway.authorizeStatus("M-1", 1_000, "ok", testTime.now());
        String extTxId = mockExtTxId("M-1");
        mockGateway.armAcquisitionFault("ACQ-1", "REJECT", 0);

        assertThat(mockGateway.submitAcquisition("ACQ-1", "PURCHASE", extTxId, null, 1_000, "M001", DATE))
                .isEqualTo(200);
        assertThat(mockGateway.stats().acquisitionCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isEqualTo(1);

        testTime.advance(Duration.ofDays(1));
        String file = new String(mockGateway.settlementFile("acquisitions", DATE), StandardCharsets.UTF_8);

        assertThat(file).startsWith("HEADER,ACQUISITIONS,A,2026-12-16,PARTIAL\n").contains("ACQ-1", "REJECTED");
    }

    private static String mockExtTxId(String requestId) throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                PreparedStatement statement =
                        connection.prepareStatement("SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?")) {
            statement.setString(1, requestId);
            try (ResultSet rs = statement.executeQuery()) {
                return (String) readRows(rs).getFirst().get("ext_tx_id");
            }
        }
    }

    @Test
    void ledgerSnapshotDetectsChange() {
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);

        jdbcTemplate.update("INSERT INTO point_account (member_id, balance, reserved, version, created_at,"
                + " updated_at) VALUES (1, 0, 0, 0, NOW(6), NOW(6))");

        assertThatThrownBy(() -> LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("point_account");
    }
}

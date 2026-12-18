package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** 기본 설정(mockpg.admin.reset-enabled=false)에서는 초기화 엔드포인트가 없고 기록이 보존된다. */
class ResetDisabledTest extends MockDatabaseTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    AuthorizationStore store;

    @Test
    void resetIsBlockedAndRowsArePreserved() throws Exception {
        String approvedId = "reset-blocked-approved";
        String notProcessedId = "reset-blocked-np";
        try {
            var approved = (AuthorizationStore.Recorded) store.authorize(approvedId, 100, "tok", Instant.now());
            jdbcTemplate.update("""
                    INSERT INTO mock_authorization (request_id, status, amount, requested_at, created_at)
                    VALUES (?, 'NOT_PROCESSED', 100, NOW(6), NOW(6))
                    """, notProcessedId);

            mockMvc.perform(post("/admin/reset")).andExpect(status().isNotFound());

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM mock_authorization WHERE request_id = ?", String.class, approvedId))
                    .isEqualTo("APPROVED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?", String.class, approvedId))
                    .isEqualTo(approved.result().extTxId());
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM mock_authorization WHERE request_id = ?", String.class, notProcessedId))
                    .isEqualTo("NOT_PROCESSED");
            // stats는 준비 확인용으로 항상 열려 있다
            mockMvc.perform(get("/admin/stats")).andExpect(status().isOk());
        } finally {
            jdbcTemplate.update("DELETE FROM mock_authorization WHERE request_id IN (?, ?)",
                    approvedId, notProcessedId);
        }
    }
}

package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.support.MutableClock;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 운영 API(설계 5.7): 목록, 재시도, 토큰 인증, 감사 로그. */
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class OpsRecoveryTaskApiTest extends RecoveryScenarios {

    private static final String BASE = "/v1/ops/recovery-tasks";
    private static final String OPERATOR = "op-kim_1";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    MutableClock clock;
    @MockitoSpyBean
    OpsAuditLogRepository auditLogs;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions list(String query) throws Exception {
        return mockMvc.perform(authed(get(BASE + (query.isEmpty() ? "" : "?" + query))));
    }

    private ResultActions retry(long taskId) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/" + taskId + "/retry")));
    }

    private long taskId(Sending s) {
        return jdbcTemplate.queryForObject("SELECT id FROM recovery_task WHERE attempt_id = ?", Long.class,
                s.attemptId());
    }

    private void park(Sending s) {
        jdbcTemplate.update("UPDATE recovery_task SET state = 'PARKED', apply_failure_count = 3,"
                + " last_failure = 'APPLY_ROLLBACK', parked_at = ? WHERE attempt_id = ?",
                java.sql.Timestamp.from(testTime.now()), s.attemptId());
    }

    private Map<String, Object> task(Sending s) {
        return taskRow(s.attemptId());
    }

    private long auditCount() {
        return count("SELECT COUNT(*) FROM ops_audit_log");
    }

    private List<Long> ids(ResultActions result) throws Exception {
        String json = result.andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.<List<Number>>read(json, "$.items[*].taskId").stream()
                .map(Number::longValue).toList();
    }

    /** next_run_at 순서가 a < b < c < d가 되는 작업 네 개: a PENDING, b PARKED, c DONE, d 취소 조회 PENDING. */
    private Sending[] mixedTasks() {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        Sending c = prepareSending("O-C", "token");
        Sending d = prepareSending("O-D", "token");
        Sending[] all = {a, b, c, d};
        for (int i = 0; i < all.length; i++) {
            jdbcTemplate.update("UPDATE recovery_task SET next_run_at = ?, created_at = ? WHERE attempt_id = ?",
                    java.sql.Timestamp.from(testTime.now().plusSeconds(100 + i)),
                    java.sql.Timestamp.from(testTime.now().minus(Duration.ofDays(3 - i))), all[i].attemptId());
        }
        park(b);
        jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE attempt_id = ?", c.attemptId());
        jdbcTemplate.update("UPDATE recovery_task SET task_type = 'INQUIRE_CANCELLATION', last_outcome = 'PENDING'"
                + " WHERE attempt_id = ?", d.attemptId());
        return all;
    }

    @Test
    void listFiltersByStateTypeOutcomeAndDate() throws Exception {
        Sending[] t = mixedTasks();
        long a = taskId(t[0]);
        long b = taskId(t[1]);
        long c = taskId(t[2]);
        long d = taskId(t[3]);

        assertThat(ids(list(""))).containsExactly(a, b, c, d);
        assertThat(ids(list("state=PARKED"))).containsExactly(b);
        assertThat(ids(list("state=PARKED&state=DONE"))).containsExactly(b, c);
        assertThat(ids(list("type=INQUIRE_CANCELLATION"))).containsExactly(d);
        assertThat(ids(list("type=INQUIRE_AUTHORIZATION"))).containsExactly(a, b, c);
        assertThat(ids(list("outcome=PENDING"))).containsExactly(d);
        // created_at은 a가 가장 오래됐다. from 이상, to 미만
        Instant now = testTime.now();
        String from = now.minus(Duration.ofDays(2)).toString();
        assertThat(ids(list("from=" + from))).containsExactly(b, c, d);
        assertThat(ids(list("to=" + from))).containsExactly(a);
        assertThat(ids(list("from=" + now.minus(Duration.ofDays(2)) + "&to=" + now.minus(Duration.ofDays(1)))))
                .containsExactly(b);
        list("state=PARKED").andExpect(jsonPath("$.items[0].paymentId").value(t[1].paymentId()))
                .andExpect(jsonPath("$.items[0].attemptId").value(t[1].attemptId()))
                .andExpect(jsonPath("$.items[0].state").value("PARKED"))
                .andExpect(jsonPath("$.items[0].lastFailure").value("APPLY_ROLLBACK"))
                .andExpect(jsonPath("$.items[0].applyFailureCount").value(3))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void listPaginates() throws Exception {
        Sending[] t = mixedTasks();
        long a = taskId(t[0]);
        long b = taskId(t[1]);
        long c = taskId(t[2]);
        long d = taskId(t[3]);

        assertThat(ids(list("size=2&page=0"))).containsExactly(a, b);
        assertThat(ids(list("size=2&page=1"))).containsExactly(c, d);
        assertThat(ids(list("size=2&page=2"))).isEmpty();
        list("size=2&page=1").andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(4));
        list("").andExpect(jsonPath("$.size").value(20));
    }

    @Test
    void listHidesAmountsAndExternalIds() throws Exception {
        mixedTasks();

        String json = list("").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(json).doesNotContain("amount", "extTxId", "merchantRequestId", "ext_tx_id");
        assertThat(json).contains("taskId", "paymentId", "nextRunAt");
    }

    @Test
    void invalidFiltersAre400() throws Exception {
        for (String query : List.of("state=BOGUS", "size=0", "size=101", "size=abc", "page=-1", "type=BOGUS",
                "outcome=BOGUS", "from=abc", "to=2026-13-45",
                "from=2026-12-17T00:00:00Z&to=2026-12-16T00:00:00Z")) {
            list(query).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        list("size=100").andExpect(status().isOk());
    }

    @Test
    void retryParkedTaskResumes() throws Exception {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        park(s);
        long taskId = taskId(s);
        Instant now = testTime.now();

        retry(taskId).andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").value(taskId))
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.applyFailureCount").value(0))
                .andExpect(jsonPath("$.parkedAt").doesNotExist())
                .andExpect(jsonPath("$.lastFailure").value("APPLY_ROLLBACK"))
                .andExpect(jsonPath("$.nextRunAt").value(now.toString()));

        Map<String, Object> audit = jdbcTemplate.queryForMap("SELECT * FROM ops_audit_log");
        assertThat(audit.get("operator_id")).isEqualTo(OPERATOR);
        assertThat(audit.get("action")).isEqualTo("RETRY_RECOVERY_TASK");
        assertThat(audit.get("target_type")).isEqualTo("RECOVERY_TASK");
        assertThat(audit.get("target_id")).isEqualTo(taskId);
        assertThat(audit.get("before_state")).isEqualTo("PARKED");
        assertThat(audit.get("after_state")).isEqualTo("PENDING");
        // 재시도는 조회만 예약한다. 다음 runOnce가 작업을 처리해 확정한다
        assertThat(worker.runOnce("worker-ops")).isEqualTo(1);
        assertThat(task(s).get("state")).isEqualTo("DONE");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
    }

    @Test
    void retryPendingMovesNextRunAt() throws Exception {
        Sending s = prepareSending("O-1", "token");
        jdbcTemplate.update("UPDATE recovery_task SET next_run_at = ? WHERE attempt_id = ?",
                java.sql.Timestamp.from(testTime.now().plus(Duration.ofHours(1))), s.attemptId());
        long taskId = taskId(s);

        retry(taskId).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.nextRunAt").value(testTime.now().toString()));

        assertThat(task(s).get("state")).isEqualTo("PENDING");
        Map<String, Object> audit = jdbcTemplate.queryForMap("SELECT * FROM ops_audit_log");
        assertThat(audit.get("before_state")).isEqualTo("PENDING");
        assertThat(audit.get("after_state")).isEqualTo("PENDING");
    }

    @Test
    void retryLeasedIs409() throws Exception {
        Sending s = prepareSending("O-1", "token");
        jdbcTemplate.update("UPDATE recovery_task SET lease_owner = 'w', lease_until = ? WHERE attempt_id = ?",
                java.sql.Timestamp.from(testTime.now().plusSeconds(30)), s.attemptId());
        long version = (long) task(s).get("version");

        retry(taskId(s)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_IN_PROGRESS"));

        assertThat(auditCount()).isZero();
        assertThat(task(s).get("version")).isEqualTo(version);
    }

    @Test
    void retryDoneIs409AndMissingIs404() throws Exception {
        Sending s = prepareSending("O-1", "token");
        jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE attempt_id = ?", s.attemptId());

        retry(taskId(s)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_DONE"));
        retry(999_999L).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));

        assertThat(auditCount()).isZero();
    }

    @Test
    void retryAuditFailureRollsBackTaskChange() throws Exception {
        Sending s = prepareSending("O-1", "token");
        park(s);
        long taskId = taskId(s);
        long version = (long) task(s).get("version");
        doThrow(new IllegalStateException("audit-boom")).when(auditLogs).save(any());

        assertThatThrownBy(() -> retry(taskId)).hasRootCauseMessage("audit-boom");

        assertThat(task(s).get("state")).isEqualTo("PARKED");
        assertThat(task(s).get("version")).isEqualTo(version);
        assertThat(task(s).get("parked_at")).isNotNull();
        assertThat(auditCount()).isZero();
    }

    @Test
    void repeatedRetryAtSameInstantWritesOneAuditRow() throws Exception {
        Sending s = prepareSending("O-1", "token");
        park(s);
        long taskId = taskId(s);
        // 나노초가 남은 시각. 서비스가 마이크로초로 절삭하지 않으면 두 번째 호출이 변경으로 오판된다
        clock.set(testTime.now().plusNanos(123_456_789));
        long tasksBefore = count("SELECT COUNT(*) FROM recovery_task");

        retry(taskId).andExpect(status().isOk());
        long versionAfterFirst = (long) task(s).get("version");
        retry(taskId).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING"));

        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isEqualTo(tasksBefore);
        assertThat(auditCount()).isEqualTo(1);
        assertThat(task(s).get("version")).isEqualTo(versionAfterFirst);
    }

    @Test
    void repeatedRetryAfterClockAdvanceWritesAuditRow() throws Exception {
        Sending s = prepareSending("O-1", "token");
        jdbcTemplate.update("UPDATE recovery_task SET next_run_at = ? WHERE attempt_id = ?",
                java.sql.Timestamp.from(testTime.now().plus(Duration.ofHours(1))), s.attemptId());
        long taskId = taskId(s);
        long version = (long) task(s).get("version");

        retry(taskId).andExpect(status().isOk());
        clock.set(clock.instant().plusSeconds(60));
        retry(taskId).andExpect(status().isOk());

        assertThat(auditCount()).isEqualTo(2);
        assertThat(task(s).get("version")).isEqualTo(version + 2);
    }

    @Test
    void missingOrWrongTokenIs401() throws Exception {
        assertUnauthorized(get(BASE).header("X-Operator-Id", OPERATOR));
        assertUnauthorized(get(BASE).header("X-Ops-Token", "wrong-token").header("X-Operator-Id", OPERATOR));
        assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN.toUpperCase()).header("X-Operator-Id", OPERATOR));
        assertUnauthorized(post(BASE + "/1/retry").header("X-Operator-Id", OPERATOR));
        assertThat(auditCount()).isZero();
    }

    @Test
    void tokenWithWhitespaceIs401() throws Exception {
        assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN + " ").header("X-Operator-Id", OPERATOR));
        assertUnauthorized(get(BASE).header("X-Ops-Token", " " + OPS_TOKEN).header("X-Operator-Id", OPERATOR));
    }

    @Test
    void malformedOperatorIdIs401() throws Exception {
        assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN));
        for (String bad : List.of("a".repeat(65), "a b", "a/b", "")) {
            assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", bad));
        }
        mockMvc.perform(get(BASE).header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", "a".repeat(64)))
                .andExpect(status().isOk());
    }

    @Test
    void tokenIsNotLogged(CapturedOutput output) throws Exception {
        String wrong = "wrong-secret-token-xyz";
        list("").andExpect(status().isOk());
        retry(999_999L).andExpect(status().isNotFound());
        assertUnauthorized(get(BASE).header("X-Ops-Token", wrong).header("X-Operator-Id", OPERATOR));

        assertThat(output.getAll()).doesNotContain(OPS_TOKEN).doesNotContain(wrong);
    }

    private void assertUnauthorized(MockHttpServletRequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));
    }
}

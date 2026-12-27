package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryResult;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    @Autowired
    com.paymentlab.recovery.infrastructure.RecoveryTaskRepository taskRepository;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions list(String query) throws Exception {
        return mockMvc.perform(authed(get(BASE + (query.isEmpty() ? "" : "?" + query))));
    }

    private ResultActions retry(long taskId) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/" + taskId + "/retry")));
    }

    /** JVM 기본 시간대와 무관하게 UTC 시각 그대로 DATETIME에 저장되도록 LocalDateTime으로 바꾼다. */
    private static java.time.LocalDateTime utc(Instant instant) {
        return java.time.LocalDateTime.ofInstant(instant, java.time.ZoneOffset.UTC);
    }

    private long taskId(Sending s) {
        return jdbcTemplate.queryForObject("SELECT id FROM recovery_task WHERE attempt_id = ?", Long.class,
                s.attemptId());
    }

    private void park(Sending s) {
        jdbcTemplate.update("UPDATE recovery_task SET state = 'PARKED', apply_failure_count = 3,"
                + " last_failure = 'APPLY_ROLLBACK', parked_at = ? WHERE attempt_id = ?",
                utc(testTime.now()), s.attemptId());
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
                    utc(testTime.now().plusSeconds(100 + i)),
                    utc(testTime.now().minus(Duration.ofDays(3 - i))), all[i].attemptId());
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
    void listFiltersCompensationSendTaskByType() throws Exception {
        Sending compensation = prepareSending("O-S", "token");
        Sending inquiry = prepareSending("O-I", "token");
        park(compensation);
        park(inquiry);
        jdbcTemplate.update("UPDATE recovery_task SET task_type = 'SEND_COMPENSATION_CANCEL' WHERE attempt_id = ?",
                compensation.attemptId());

        list("type=SEND_COMPENSATION_CANCEL&state=PARKED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(taskId(compensation)))
                .andExpect(jsonPath("$.items[0].taskType").value("SEND_COMPENSATION_CANCEL"));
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
    void noResponseTasksAreListedAndRetried() throws Exception {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        assertThat(worker.runOnce("worker-ops")).isEqualTo(1);
        // 아직 조회하지 않은 작업은 필터에 걸리지 않아야 한다
        prepareSending("O-2", "token");
        long taskId = taskId(s);

        list("outcome=NO_RESPONSE").andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(taskId))
                .andExpect(jsonPath("$.items[0].lastOutcome").value("NO_RESPONSE"));

        retry(taskId).andExpect(status().isOk())
                .andExpect(jsonPath("$.lastOutcome").value("NO_RESPONSE"))
                .andExpect(jsonPath("$.nextRunAt").value(testTime.now().toString()));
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
                utc(testTime.now().plus(Duration.ofHours(1))), s.attemptId());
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
                utc(testTime.now().plusSeconds(30)), s.attemptId());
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
                utc(testTime.now().plus(Duration.ofHours(1))), s.attemptId());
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

    // ---- 외부 리뷰 수정 회귀 (M-1, M-2, L-1, L-2) ----

    @Test
    void duplicateOperatorIdIs401AndKeepsTaskUntouched() throws Exception {
        Sending s = prepareSending("O-1", "token");
        park(s);
        long taskId = taskId(s);
        Map<String, Object> before = task(s);

        assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", "first", "second"));
        assertUnauthorized(post(BASE + "/" + taskId + "/retry").header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", "first", "second"));
        // 유효한 첫 값 뒤에 형식이 틀린 값이 붙어도 거부한다
        assertUnauthorized(post(BASE + "/" + taskId + "/retry").header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", "first", "a b"));

        assertThat(task(s)).isEqualTo(before);
        assertThat(auditCount()).isZero();
    }

    @Test
    void duplicateTokenIs401AndKeepsTaskUntouched() throws Exception {
        Sending s = prepareSending("O-1", "token");
        park(s);
        long taskId = taskId(s);
        Map<String, Object> before = task(s);

        assertUnauthorized(get(BASE).header("X-Ops-Token", OPS_TOKEN, "other").header("X-Operator-Id", OPERATOR));
        assertUnauthorized(post(BASE + "/" + taskId + "/retry").header("X-Ops-Token", OPS_TOKEN, "other")
                .header("X-Operator-Id", OPERATOR));
        assertUnauthorized(post(BASE + "/" + taskId + "/retry").header("X-Ops-Token", OPS_TOKEN, OPS_TOKEN)
                .header("X-Operator-Id", OPERATOR));

        assertThat(task(s)).isEqualTo(before);
        assertThat(auditCount()).isZero();
    }

    @Test
    void auditLogStoresTheValidatedSingleOperatorId() throws Exception {
        Sending s = prepareSending("O-1", "token");
        park(s);

        retry(taskId(s)).andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject("SELECT operator_id FROM ops_audit_log", String.class))
                .isEqualTo(OPERATOR);
    }

    @Test
    void blankOrUnsupportedStateAmongRepeatedStatesIs400() throws Exception {
        mockMvc.perform(authed(get(BASE).param("state", "PENDING", ""))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(authed(get(BASE).param("state", "", "PENDING"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(authed(get(BASE).param("state", "PENDING", "BOGUS"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(authed(get(BASE))).andExpect(status().isOk());
        mockMvc.perform(authed(get(BASE).param("state", "PENDING", "PARKED", "DONE"))).andExpect(status().isOk());
    }

    private ResultActions listWithParam(String name, String value) throws Exception {
        return mockMvc.perform(authed(get(BASE).param(name, value)));
    }

    private void assertInvalidRequest(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    /** M-1: 마이크로초보다 정밀한 경계는 마이크로초로 올림해 비교하고, 결과는 원본 경계와 같아야 한다. */
    @Test
    void nanosecondBoundariesAreRoundedUpToMicros() throws Exception {
        Instant t = Instant.parse("2026-12-16T01:00:00Z");
        Instant tPlus1us = t.plus(Duration.ofNanos(1_000));
        Sending first = prepareSending("O-N1", "token");
        Sending second = prepareSending("O-N2", "token");
        jdbcTemplate.update("UPDATE recovery_task SET created_at = ? WHERE attempt_id = ?", utc(t),
                first.attemptId());
        jdbcTemplate.update("UPDATE recovery_task SET created_at = ? WHERE attempt_id = ?", utc(tPlus1us),
                second.attemptId());
        long a = taskId(first);
        long b = taskId(second);

        assertThat(ids(listWithParam("from", "2026-12-16T01:00:00.000000001Z"))).containsExactly(b);
        assertThat(ids(listWithParam("to", "2026-12-16T01:00:00.000000001Z"))).containsExactly(a);
        assertThat(ids(listWithParam("from", t.toString()))).containsExactly(a, b);
        assertThat(ids(listWithParam("to", tPlus1us.toString()))).containsExactly(a);
        mockMvc.perform(authed(get(BASE).param("from", t.toString()).param("to", t.toString())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        // 올림하면 같아지지만 원본 기준으로 from이 to보다 뒤이므로 400이다
        assertInvalidRequest(mockMvc.perform(authed(get(BASE)
                .param("from", "2026-12-16T01:00:00.000000002Z")
                .param("to", "2026-12-16T01:00:00.000000001Z"))));
    }

    /** M-2: DATETIME(6) 범위 안은 200, 올림 후 포함해 밖이면 조회 전에 400. */
    @Test
    void datesOutsideDatetimeRangeAre400() throws Exception {
        for (String name : List.of("from", "to")) {
            listWithParam(name, "1000-01-01T00:00:00Z").andExpect(status().isOk());
            listWithParam(name, "9999-12-31T23:59:59.999999Z").andExpect(status().isOk());
            for (String outOfRange : List.of("0999-12-31T23:59:59.999999Z", "9999-12-31T23:59:59.9999991Z",
                    "+10000-01-01T00:00:00Z")) {
                assertInvalidRequest(listWithParam(name, outOfRange));
            }
        }
    }

    /** L-1: 명시적 빈 state/outcome은 400이고, 생략하면 필터가 없다. */
    @Test
    void explicitEmptyStateOrOutcomeIs400() throws Exception {
        Sending[] t = mixedTasks();
        long a = taskId(t[0]);
        long b = taskId(t[1]);
        long c = taskId(t[2]);
        long d = taskId(t[3]);

        assertInvalidRequest(listWithParam("state", ""));
        assertInvalidRequest(listWithParam("state", "  "));
        assertInvalidRequest(listWithParam("outcome", ""));
        assertInvalidRequest(listWithParam("outcome", " "));
        assertInvalidRequest(mockMvc.perform(authed(get(BASE).param("state", "PENDING", ""))));
        assertInvalidRequest(mockMvc.perform(authed(get(BASE).param("state", "", "PENDING"))));
        assertThat(ids(list(""))).containsExactly(a, b, c, d);
        assertThat(ids(listWithParam("outcome", "PENDING"))).containsExactly(d);
        assertThat(ids(mockMvc.perform(authed(get(BASE).param("state", "PARKED", "DONE")))))
                .containsExactly(b, c);
    }

    @Test
    void pageOffsetBeyondIntRangeIs400() throws Exception {
        list("page=2147483647").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        list("size=100&page=21474836").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        list("size=100&page=21474837").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void retryJudgesLeaseAtTheInstantTheTaskLockWasAcquired() throws Exception {
        Sending s = prepareSending("O-1", "token");
        Instant leaseUntil = testTime.now().plusSeconds(30);
        jdbcTemplate.update("UPDATE recovery_task SET lease_owner = 'w', lease_until = ? WHERE attempt_id = ?",
                utc(leaseUntil), s.attemptId());
        long taskId = taskId(s);
        // 잠금을 기다리는 동안 시계가 lease_until과 같은 시각까지 흐른 경우: 아직 유효하다
        retryBlockedUntilClockIs(taskId, leaseUntil).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_IN_PROGRESS"));
        assertThat(auditCount()).isZero();

        // lease_until을 지난 시각(나노초 포함)에 잠금을 얻은 경우: 만료됐으므로 재시도된다
        Instant lockedAt = leaseUntil.plusSeconds(1).plusNanos(123_456_789);
        Instant truncated = lockedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS);

        retryBlockedUntilClockIs(taskId, lockedAt).andExpect(status().isOk())
                .andExpect(jsonPath("$.nextRunAt").value(truncated.toString()));

        String fmt = "'%Y-%m-%dT%H:%i:%s.%fZ'";
        String expected = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
                .withZone(java.time.ZoneOffset.UTC).format(truncated);
        assertThat(jdbcTemplate.queryForObject("SELECT DATE_FORMAT(next_run_at, " + fmt
                + ") FROM recovery_task WHERE id = ?", String.class, taskId)).isEqualTo(expected);
        assertThat(jdbcTemplate.queryForObject("SELECT DATE_FORMAT(created_at, " + fmt
                + ") FROM ops_audit_log", String.class)).isEqualTo(expected);
    }

    /**
     * 다른 트랜잭션이 작업 행을 잠근 동안 재시도 요청을 보내 대기시키고, 잠금을 풀기 직전에 시계를 옮긴다.
     * 서비스가 잠금을 얻은 뒤의 시각으로 판정하는지 실제 DB 잠금 대기로 확인한다.
     */
    private ResultActions retryBlockedUntilClockIs(long taskId, Instant instant) throws Exception {
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<ResultActions> response;
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            response = tx.execute(status -> {
                taskRepository.findForUpdateById(taskId).orElseThrow();
                java.util.concurrent.Future<ResultActions> future = executor.submit(() -> retry(taskId));
                // 요청 스레드가 recovery_task 행 잠금을 실제로 기다릴 때까지 폴링한 뒤 시계를 옮긴다
                awaitRecoveryTaskLockWait();
                clock.set(instant);
                return future;
            });
            return response.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 다른 트랜잭션이 recovery_task 행 잠금을 기다리는 상태가 될 때까지 기다린다. 고정 sleep이 아니라 상태 폴링이다. */
    private void awaitRecoveryTaskLockWait() {
        String sql = """
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks req ON req.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                JOIN performance_schema.data_locks blk ON blk.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
                WHERE req.OBJECT_SCHEMA = DATABASE() AND req.OBJECT_NAME = 'recovery_task'
                  AND blk.OBJECT_SCHEMA = req.OBJECT_SCHEMA AND blk.OBJECT_NAME = req.OBJECT_NAME
                  AND blk.INDEX_NAME <=> req.INDEX_NAME AND blk.LOCK_DATA <=> req.LOCK_DATA
                """;
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        org.springframework.jdbc.core.JdbcTemplate rootJdbc = new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Integer waits = rootJdbc.queryForObject(sql, Integer.class);
            if (waits != null && waits > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("잠금 대기 폴링 중 인터럽트되었다", e);
            }
        }
        throw new AssertionError("5초 안에 recovery_task 행의 InnoDB 잠금 대기가 관측되지 않았다"
                + "(재시도 요청이 findForUpdateById에 도달하지 못했거나 잠금이 걸리지 않았다)");
    }

    // ---- Phase 3 재시도 제한(설계 5.7 운영자 재시도) ----

    private void setAttemptStatus(Sending s, String status) {
        jdbcTemplate.update("UPDATE payment_attempt SET status = ?, lease_until = NULL,"
                + " next_check_at = IF(? = 'UNKNOWN', created_at, NULL),"
                + " not_sent_reason = IF(? = 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED', NULL) WHERE id = ?",
                status, status, status, s.attemptId());
    }

    private void assertRetryRefused(Sending s, String code) throws Exception {
        Map<String, Object> before = task(s);

        retry(taskId(s)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));

        assertThat(task(s)).isEqualTo(before);
        assertThat(auditCount()).isZero();
    }

    /** 2b 일반 조회 작업에도 적용된다. PARKED와 PENDING 모두 작업을 바꾸기 전에 거부한다. */
    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "REJECTED", "NOT_SENT"})
    void retryOfInquiryTaskWithTerminalAttemptIs409(String attemptStatus) throws Exception {
        Sending parked = prepareSending("O-T1", "token");
        setAttemptStatus(parked, attemptStatus);
        park(parked);
        Sending pending = prepareSending("O-T2", "token");
        setAttemptStatus(pending, attemptStatus);
        jdbcTemplate.update("UPDATE recovery_task SET next_run_at = ? WHERE attempt_id = ?",
                utc(testTime.now().plus(Duration.ofHours(1))), pending.attemptId());

        assertRetryRefused(parked, "OPS_RETRY_NOT_ALLOWED");
        assertRetryRefused(pending, "OPS_RETRY_NOT_ALLOWED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SENDING", "UNKNOWN"})
    void retryOfOpenInquiryTaskStillWorks(String attemptStatus) throws Exception {
        Sending s = prepareSending("O-1", "token");
        setAttemptStatus(s, attemptStatus);
        park(s);

        retry(taskId(s)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING"));

        assertThat(auditCount()).isEqualTo(1);
    }

    /** DONE과 유효한 lease의 응답은 재시도 제한보다 우선한다. */
    @Test
    void doneAndLeasedAnswersPrecedeRetryRestriction() throws Exception {
        Sending done = prepareSending("O-D", "token");
        setAttemptStatus(done, "REJECTED");
        jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE attempt_id = ?", done.attemptId());
        Sending leased = prepareSending("O-L", "token");
        setAttemptStatus(leased, "REJECTED");
        jdbcTemplate.update("UPDATE recovery_task SET lease_owner = 'w', lease_until = ? WHERE attempt_id = ?",
                utc(testTime.now().plusSeconds(30)), leased.attemptId());

        assertRetryRefused(done, "TASK_DONE");
        assertRetryRefused(leased, "TASK_IN_PROGRESS");

        // lease가 만료되면 종료된 Attempt 규칙이 적용된다
        testTime.advance(Duration.ofSeconds(31));
        assertRetryRefused(leased, "OPS_RETRY_NOT_ALLOWED");
    }

    /** Attempt 상태는 잠그지 않고 읽는다. 다른 트랜잭션이 Attempt 행을 잠근 동안에도 재시도가 끝나야 한다. */
    @ParameterizedTest
    @ValueSource(strings = {"SENDING", "UNKNOWN"})
    void retryDoesNotWaitForAttemptRowLock(String attemptStatus) throws Exception {
        Sending s = prepareSending("O-1", "token");
        setAttemptStatus(s, attemptStatus);
        park(s);
        long taskId = taskId(s);
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            tx.executeWithoutResult(transaction -> {
                jdbcTemplate.queryForObject("SELECT id FROM payment_attempt WHERE id = ? FOR UPDATE", Long.class,
                        s.attemptId());
                java.util.concurrent.Future<ResultActions> response = executor.submit(() -> retry(taskId));
                // 잠금을 풀기 전(트랜잭션 안)에 응답이 와야 한다
                try {
                    response.get(5, java.util.concurrent.TimeUnit.SECONDS).andExpect(status().isOk());
                } catch (Exception e) {
                    throw new AssertionError("Attempt 행 잠금이 풀리기 전에 재시도가 끝나지 않았다", e);
                }
            });
        } finally {
            executor.shutdownNow();
        }
        assertThat(task(s).get("state")).isEqualTo("PENDING");
    }

    // ---- 최종 리뷰 수정 회귀 (F-1) ----

    @Test
    void unknownOpsPathWithoutTokenIs401NotServerError(CapturedOutput output) throws Exception {
        var unknown = mockMvc.perform(get("/v1/ops/nope")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn().getResponse();
        var known = mockMvc.perform(get(BASE)).andExpect(status().isUnauthorized()).andReturn().getResponse();

        // 기존 컨트롤러 경로의 401과 같은 형태(instance를 뺀 모든 필드)여야 한다
        java.util.Map<String, Object> unknownBody = new java.util.TreeMap<>(
                com.jayway.jsonpath.JsonPath.<Map<String, Object>>read(unknown.getContentAsString(), "$"));
        java.util.Map<String, Object> knownBody = new java.util.TreeMap<>(
                com.jayway.jsonpath.JsonPath.<Map<String, Object>>read(known.getContentAsString(), "$"));
        unknownBody.remove("instance");
        knownBody.remove("instance");
        assertThat(unknownBody).isEqualTo(knownBody);
        assertThat(unknown.getContentType()).isEqualTo(known.getContentType());
        assertThat(unknown.getContentAsString()).doesNotContain(OPS_TOKEN);
        assertThat(output.getAll()).doesNotContain("ERROR");
    }

    @Test
    void unknownOpsPathWithValidTokenIs404() throws Exception {
        mockMvc.perform(authed(get("/v1/ops/nope"))).andExpect(status().isNotFound());
    }

    // ---- 최종 리뷰 수정 회귀 (F-6) ----

    @Test
    void taskWithoutResolvablePaymentShowsNullPaymentId() throws Exception {
        Sending s = prepareSending("O-NP", "token");
        // FK로 막혀 실제로는 생기지 않는 상태를 같은 연결에서 FK 검사를 잠시 끄고 만든다
        jdbcTemplate.execute((java.sql.Connection connection) -> {
            try (java.sql.Statement statement = connection.createStatement()) {
                statement.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    statement.executeUpdate("UPDATE payment_attempt SET leg_id = 999999999 WHERE id = " + s.attemptId());
                } finally {
                    statement.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });

        list("").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].taskId").value(taskId(s)))
                .andExpect(jsonPath("$.items[0].paymentId").value(org.hamcrest.Matchers.nullValue()));
        retry(taskId(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(org.hamcrest.Matchers.nullValue()));
    }

    private void assertUnauthorized(MockHttpServletRequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));
    }
}

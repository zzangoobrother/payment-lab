package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import com.paymentlab.support.EarnRaceGate;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 포인트 적립·잔액 조회 운영 API(설계 5.8). */
@AutoConfigureMockMvc
class OpsPointApiTest extends IntegrationTest {

    private static final String BASE = "/v1/ops/points";
    private static final String OPERATOR = "op-kim_1";
    private static final long MEMBER = 7L;

    @Autowired
    MockMvc mockMvc;
    @MockitoSpyBean
    OpsAuditLogRepository auditLogs;
    @MockitoSpyBean
    PointLotRepository lots;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions earnRaw(String body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/earn")).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions earn(long memberId, long amount, Instant expiresAt, String earnRef) throws Exception {
        return earnRaw(body(memberId, amount, expiresAt, earnRef));
    }

    private static String body(long memberId, long amount, Instant expiresAt, String earnRef) {
        return "{\"memberId\":" + memberId + ",\"amount\":" + amount + ",\"expiresAt\":\"" + expiresAt
                + "\",\"earnRef\":\"" + earnRef + "\"}";
    }

    private ResultActions balance(long memberId) throws Exception {
        return mockMvc.perform(authed(get(BASE + "/" + memberId)));
    }

    private Instant inDays(int days) {
        return testTime.now().plus(days, ChronoUnit.DAYS);
    }

    private long count(String sql) {
        return jdbcTemplate.queryForObject(sql, Long.class);
    }

    private long accounts() {
        return count("SELECT COUNT(*) FROM point_account");
    }

    private long lotCount() {
        return count("SELECT COUNT(*) FROM point_lot");
    }

    private long earnEntries() {
        return count("SELECT COUNT(*) FROM point_ledger WHERE action = 'EARN'");
    }

    private long auditCount() {
        return count("SELECT COUNT(*) FROM ops_audit_log");
    }

    @Test
    void earnCreatesAccountLotAndLedger() throws Exception {
        Instant expiresAt = inDays(30);

        earn(MEMBER, 30_000, expiresAt, "E-1").andExpect(status().isCreated())
                .andExpect(jsonPath("$.memberId").value(MEMBER))
                .andExpect(jsonPath("$.amount").value(30_000))
                .andExpect(jsonPath("$.expiresAt").value(expiresAt.toString()))
                .andExpect(jsonPath("$.replayed").value(false));

        balance(MEMBER).andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(30_000))
                .andExpect(jsonPath("$.reserved").value(0))
                .andExpect(jsonPath("$.available").value(30_000))
                .andExpect(jsonPath("$.spendable").value(30_000))
                .andExpect(jsonPath("$.lots.length()").value(1))
                .andExpect(jsonPath("$.lots[0].remaining").value(30_000));
        assertThat(earnEntries()).isEqualTo(1);
        Map<String, Object> audit = jdbcTemplate.queryForMap("SELECT * FROM ops_audit_log");
        assertThat(audit).containsEntry("operator_id", OPERATOR).containsEntry("action", "EARN_POINTS")
                .containsEntry("target_type", "POINT_LOT")
                .containsEntry("target_id", count("SELECT id FROM point_lot"))
                .containsEntry("before_state", "NONE").containsEntry("after_state", "EARNED");
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void sameEarnRefReplaysAndDifferentContentIs409() throws Exception {
        Instant expiresAt = inDays(30);
        earn(MEMBER, 30_000, expiresAt, "E-1").andExpect(status().isCreated());

        earn(MEMBER, 30_000, expiresAt, "E-1").andExpect(status().isOk())
                .andExpect(jsonPath("$.lotId").value(count("SELECT id FROM point_lot")))
                .andExpect(jsonPath("$.replayed").value(true));
        earn(MEMBER, 30_001, expiresAt, "E-1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EARN_REF_CONFLICT"));

        assertThat(earnEntries()).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void replayAfterExpiryIs200NotValidation400() throws Exception {
        Instant expiresAt = inDays(1);
        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isCreated());
        testTime.advance(Duration.ofDays(2));

        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isOk());
        earn(MEMBER, 9_000, expiresAt, "E-1").andExpect(status().isConflict());

        assertThat(earnEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void newEarnWithPastExpiryIs400() throws Exception {
        earn(MEMBER, 10_000, testTime.now(), "E-1").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        assertThat(accounts()).isZero();
        assertThat(auditCount()).isZero();
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void malformedRequestIs400() throws Exception {
        String valid = "\"2027-01-01T00:00:00Z\"";
        List<String> bodies = List.of(
                "{\"amount\":1,\"expiresAt\":" + valid + ",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"expiresAt\":" + valid + ",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":0,\"expiresAt\":" + valid + ",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":-1,\"expiresAt\":" + valid + ",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":1.5,\"expiresAt\":" + valid + ",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":1,\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":\"tomorrow\",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":\"+10000-01-01T00:00:00Z\",\"earnRef\":\"E\"}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":" + valid + "}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":" + valid + ",\"earnRef\":\"\"}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":" + valid + ",\"earnRef\":\" \"}",
                "{\"memberId\":7,\"amount\":1,\"expiresAt\":" + valid + ",\"earnRef\":\"" + "a".repeat(65) + "\"}",
                "{");
        for (String body : bodies) {
            earnRaw(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mockMvc.perform(authed(get(BASE + "/abc"))).andExpect(status().isBadRequest());

        assertThat(accounts()).isZero();
    }

    @Test
    void concurrentSameEarnRefCreatesOneLot() throws Exception {
        String body = body(MEMBER, 10_000, inDays(30), "E-1");
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<Integer> statuses = EarnRaceGate.together(
                () -> earnRaw(body).andReturn().getResponse().getStatus(),
                () -> earnRaw(body).andReturn().getResponse().getStatus());

        assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        // 두 요청의 첫 조회 + 진 쪽의 새 트랜잭션 재조회
        assertThat(lookups).hasValue(3);
        assertThat(lotCount()).isEqualTo(1);
        assertThat(earnEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void concurrentFirstEarnsOfSameMemberShareOneAccount() throws Exception {
        Instant expiresAt = inDays(30);
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<Integer> statuses = EarnRaceGate.together(
                () -> earn(MEMBER, 10_000, expiresAt, "E-1").andReturn().getResponse().getStatus(),
                () -> earn(MEMBER, 5_000, expiresAt, "E-2").andReturn().getResponse().getStatus());

        assertThat(statuses).containsExactly(201, 201);
        assertThat(lookups).hasValue(2);
        assertThat(accounts()).isEqualTo(1);
        assertThat(lotCount()).isEqualTo(2);
        assertThat(count("SELECT balance FROM point_account")).isEqualTo(15_000);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void balanceSeparatesAvailableAndSpendable() throws Exception {
        earn(MEMBER, 8_000, inDays(1), "E-soon").andExpect(status().isCreated());
        earn(MEMBER, 2_000, inDays(30), "E-late").andExpect(status().isCreated());
        testTime.advance(Duration.ofDays(1));

        balance(MEMBER).andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(10_000))
                .andExpect(jsonPath("$.spendable").value(2_000))
                // 만료일 오름차순
                .andExpect(jsonPath("$.lots[0].earnRef").value("E-soon"))
                .andExpect(jsonPath("$.lots[1].earnRef").value("E-late"));
        balance(999).andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(0))
                .andExpect(jsonPath("$.lots.length()").value(0));
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void pointsApiRequiresOpsToken() throws Exception {
        mockMvc.perform(post(BASE + "/earn").contentType(MediaType.APPLICATION_JSON)
                        .content(body(MEMBER, 1_000, inDays(1), "E-1")))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE + "/" + MEMBER)).andExpect(status().isUnauthorized());

        assertThat(accounts()).isZero();
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void auditFailureRollsBackEarn() throws Exception {
        Instant expiresAt = inDays(30);
        doThrow(new IllegalStateException("감사 로그 저장 실패")).when(auditLogs).save(any());

        // 처리되지 않은 예외는 운영에서 500이고, MockMvc에서는 그대로 던져진다
        assertThatThrownBy(() -> earn(MEMBER, 10_000, expiresAt, "E-1"))
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(accounts()).isZero();
        assertThat(lotCount()).isZero();
        assertThat(earnEntries()).isZero();

        reset(auditLogs);
        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isCreated());
        assertThat(auditCount()).isEqualTo(1);
        assertThat(earnEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void concurrentSameEarnRefWritesOneAuditLog() throws Exception {
        String body = body(MEMBER, 10_000, inDays(30), "E-1");
        EarnRaceGate.arm(lots);

        List<Integer> statuses = EarnRaceGate.together(
                () -> earnRaw(body).andReturn().getResponse().getStatus(),
                () -> earnRaw(body).andReturn().getResponse().getStatus());

        assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        assertThat(auditCount()).isEqualTo(1);
        assertThat(earnEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void earnUpToBalanceLimitSucceedsAndOneMoreIs422() throws Exception {
        Instant expiresAt = inDays(30);
        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isCreated());
        earn(MEMBER, Long.MAX_VALUE - 10_000, expiresAt, "E-max").andExpect(status().isCreated());
        assertThat(count("SELECT balance FROM point_account")).isEqualTo(Long.MAX_VALUE);
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER);
        List<Long> countsBefore = rowCounts();

        earn(MEMBER, 1, expiresAt, "E-over").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("POINT_BALANCE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.detail").value("포인트 잔액 한도를 넘는 적립입니다"));

        assertThat(rowCounts()).isEqualTo(countsBefore);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER)).isEqualTo(before);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void limitFillingEarnReplaysAs200() throws Exception {
        Instant expiresAt = inDays(30);
        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isCreated());
        earn(MEMBER, Long.MAX_VALUE - 10_000, expiresAt, "E-max").andExpect(status().isCreated());

        earn(MEMBER, Long.MAX_VALUE - 10_000, expiresAt, "E-max").andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
        earn(MEMBER, Long.MAX_VALUE - 9_999, expiresAt, "E-max").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EARN_REF_CONFLICT"));

        assertThat(earnEntries()).isEqualTo(2);
        assertThat(auditCount()).isEqualTo(2);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void concurrentSameEarnRefFillingLimitIs201And200() throws Exception {
        Instant expiresAt = inDays(30);
        earn(MEMBER, 10_000, expiresAt, "E-1").andExpect(status().isCreated());
        String body = body(MEMBER, Long.MAX_VALUE - 10_000, expiresAt, "E-max");
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<Integer> statuses = EarnRaceGate.together(
                () -> earnRaw(body).andReturn().getResponse().getStatus(),
                () -> earnRaw(body).andReturn().getResponse().getStatus());

        assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        // 두 요청의 첫 조회 + 진 쪽이 계정 잠금 뒤 한도를 판정하기 전의 재조회
        assertThat(lookups).hasValue(3);
        assertThat(count("SELECT COUNT(*) FROM point_lot WHERE earn_ref = 'E-max'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'EARN' AND ref_id = 'E-max'"))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ops_audit_log a JOIN point_lot l ON l.id = a.target_id"
                + " WHERE l.earn_ref = 'E-max'")).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(2);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void nonPositiveMemberIdIs400OnEarnAndBalance() throws Exception {
        for (long memberId : new long[] {0, -1}) {
            earn(memberId, 1_000, inDays(1), "E-1").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            balance(memberId).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        assertThat(rowCounts()).containsExactly(0L, 0L, 0L, 0L);
    }

    @Test
    void concurrentSameEarnRefDifferentAmountIs201And409() throws Exception {
        Instant expiresAt = inDays(30);
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<MockHttpServletResponse> responses = EarnRaceGate.together(
                () -> earn(MEMBER, 10_000, expiresAt, "E-1").andReturn().getResponse(),
                () -> earn(MEMBER, 5_000, expiresAt, "E-1").andReturn().getResponse());

        long winner = assertOneCreatedOneConflict(responses, "$.amount");
        assertThat(lookups).hasValue(3);
        assertThat(count("SELECT balance FROM point_account")).isEqualTo(winner);
        assertThat(rowCounts()).containsExactly(1L, 1L, 1L, 1L);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void concurrentSameEarnRefDifferentNewMembersIs201And409() throws Exception {
        Instant expiresAt = inDays(30);
        // 다른 테스트가 쓰지 않는 번호다. DELETE가 남긴 삭제 표시 행이 있으면 교착 재시도가 끼어 조회 횟수가 달라진다
        String earnRef = "E-new-members";
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<MockHttpServletResponse> responses = EarnRaceGate.together(
                () -> earn(MEMBER, 10_000, expiresAt, earnRef).andReturn().getResponse(),
                () -> earn(MEMBER + 1, 10_000, expiresAt, earnRef).andReturn().getResponse());

        long winner = assertOneCreatedOneConflict(responses, "$.memberId");
        assertThat(lookups).hasValue(3);
        // 진 쪽이 만든 신규 계정까지 롤백되어 이긴 회원의 계정만 남는다
        assertThat(count("SELECT member_id FROM point_account")).isEqualTo(winner);
        assertThat(rowCounts()).containsExactly(1L, 1L, 1L, 1L);
        PointInvariants.check(jdbcTemplate, winner);
    }

    @Test
    void concurrentSameEarnRefAtLimitDifferentAmountIs201And409() throws Exception {
        Instant expiresAt = inDays(30);
        AtomicInteger lookups = EarnRaceGate.arm(lots);

        List<MockHttpServletResponse> responses = EarnRaceGate.together(
                () -> earn(MEMBER, Long.MAX_VALUE, expiresAt, "E-1").andReturn().getResponse(),
                () -> earn(MEMBER, Long.MAX_VALUE - 1, expiresAt, "E-1").andReturn().getResponse());

        // 진 쪽은 잠금 뒤 한도 초과를 보지만, 재조회로 422가 아니라 내용 충돌로 답한다
        long winner = assertOneCreatedOneConflict(responses, "$.amount");
        assertThat(lookups).hasValue(3);
        assertThat(count("SELECT balance FROM point_account")).isEqualTo(winner);
        assertThat(rowCounts()).containsExactly(1L, 1L, 1L, 1L);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void rolledBackFirstEarnLeavesDifferentMembersAs201And409() throws Exception {
        Instant expiresAt = inDays(30);
        String earnRef = "E-rollback";
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection first = mockDbConnection(MYSQL.getDatabaseName());
                Connection watch = mockDbConnection(MYSQL.getDatabaseName())) {
            long deadlocksBefore = deadlocks(watch);
            first.setAutoCommit(false);
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            try {
                // 같은 earnRef를 먼저 넣고 커밋하지 않은 트랜잭션. 두 회원의 적립이 이 행의 유일 제약에서 기다린다
                try (Statement statement = first.createStatement()) {
                    statement.executeUpdate("INSERT INTO point_lot (member_id, earn_ref, earned_amount, remaining,"
                            + " reserved, expires_at, created_at) VALUES (99, '" + earnRef
                            + "', 1, 1, 0, '2030-01-01', '2026-01-01')");
                }
                for (long memberId : new long[] {MEMBER, MEMBER + 1}) {
                    futures.add(executor.submit(
                            () -> earn(memberId, 10_000, expiresAt, earnRef).andReturn().getResponse()));
                }
                awaitLotLockWaiters(watch, 2);
            } finally {
                first.rollback();
            }
            List<MockHttpServletResponse> responses = new ArrayList<>();
            for (Future<MockHttpServletResponse> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }

            long winner = assertOneCreatedOneConflict(responses, "$.memberId");
            // 교착이 실제로 나지 않았다면 이 테스트는 아무것도 확인하지 못한다
            assertThat(deadlocks(watch)).isGreaterThan(deadlocksBefore);
            assertThat(count("SELECT member_id FROM point_account")).isEqualTo(winner);
            assertThat(rowCounts()).containsExactly(1L, 1L, 1L, 1L);
            PointInvariants.check(jdbcTemplate, winner);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    /** InnoDB가 지금까지 감지한 교착 수. */
    private static long deadlocks(Connection root) throws SQLException {
        return queryLong(root,
                "SELECT `COUNT` FROM information_schema.INNODB_METRICS WHERE NAME = 'lock_deadlocks'");
    }

    /** point_lot에서 잠금을 기다리는 트랜잭션이 기대한 수가 될 때까지 확인한다. */
    private static void awaitLotLockWaiters(Connection root, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        long waiting = 0;
        while (System.nanoTime() < deadline) {
            waiting = queryLong(root, "SELECT COUNT(*) FROM performance_schema.data_locks"
                    + " WHERE OBJECT_SCHEMA = DATABASE() AND OBJECT_NAME = 'point_lot' AND LOCK_STATUS = 'WAITING'");
            if (waiting == expected) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(waiting).as("point_lot 잠금 대기 수").isEqualTo(expected);
    }

    private static long queryLong(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 계정·Lot·EARN·감사 로그의 행 수. */
    private List<Long> rowCounts() {
        return List.of(accounts(), lotCount(), earnEntries(), auditCount());
    }

    /** 201과 409 EARN_REF_CONFLICT가 하나씩인지 확인하고, 201 본문에서 이긴 요청의 값을 읽는다. */
    private static long assertOneCreatedOneConflict(List<MockHttpServletResponse> responses, String winnerPath)
            throws Exception {
        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(201, 409);
        long winner = 0;
        for (MockHttpServletResponse response : responses) {
            String content = response.getContentAsString(StandardCharsets.UTF_8);
            if (response.getStatus() == 201) {
                winner = ((Number) JsonPath.read(content, winnerPath)).longValue();
            } else {
                assertThat(JsonPath.<String>read(content, "$.code")).isEqualTo("EARN_REF_CONFLICT");
            }
        }
        return winner;
    }
}

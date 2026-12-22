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

import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import com.paymentlab.support.EarnRaceGate;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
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

        EarnRaceGate.together(
                () -> earnRaw(body).andReturn().getResponse().getStatus(),
                () -> earnRaw(body).andReturn().getResponse().getStatus());

        assertThat(auditCount()).isEqualTo(1);
        assertThat(earnEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }
}

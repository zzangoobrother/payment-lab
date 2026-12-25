package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.settlement.application.ChainRules;
import com.paymentlab.settlement.application.DayPlanner;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.support.RecoveryScenarios;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 일별 체인의 영업일 조회 API(4d 설계 5.9). */
@AutoConfigureMockMvc
class OpsSettlementScheduleApiTest extends RecoveryScenarios {

    private static final String BASE = "/v1/ops/settlement/schedule";
    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    DayPlanner planner;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SettlementRunRepository settlementRuns;

    private ResultActions query(String path) throws Exception {
        return mockMvc.perform(get(BASE + path).header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", "op-kim"));
    }

    private JsonNode json(String path) throws Exception {
        return jsonMapper.readTree(query(path).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private void insertDay(LocalDate date, String dayStatus, int attempts, String detail) {
        LocalDateTime opened = LocalDateTime.parse("2026-12-17T00:10:00");
        jdbcTemplate.update("""
                INSERT INTO settlement_schedule_day (business_date, status, attempts, next_attempt_at,
                    last_attempt_at, last_detail, opened_at, finished_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", date, dayStatus, attempts, opened,
                attempts == 0 ? null : opened, detail, opened, "OPEN".equals(dayStatus) ? null : opened);
    }

    private List<Map<String, Object>> rows(String table, String order) {
        return jdbcTemplate.queryForList("SELECT * FROM " + table + " ORDER BY " + order);
    }

    @Test
    void listsDaysAndShowsDerivedStepsForOneDay() throws Exception {
        paidPayment("O-1");
        submitJob.run(DAY, "A", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        importJob.run(JobType.IMPORT_PAYOUTS, DAY, "A", "ops", "테스트");
        insertDay(DAY, "OPEN", 2, "A: ④ 기다림");
        insertDay(DAY.minusDays(1), "DONE", 0, null);
        var daysBefore = rows("settlement_schedule_day", "business_date");
        var runsBefore = rows("settlement_job_run", "id");

        JsonNode list = json("/days");
        assertThat(list.get("totalElements").asLong()).isEqualTo(2);
        assertThat(list.get("page").asInt()).isZero();
        assertThat(list.get("size").asInt()).isEqualTo(20);
        JsonNode first = list.get("items").get(0);
        assertThat(first.get("businessDate").asString()).isEqualTo("2026-12-16");
        assertThat(first.get("status").asString()).isEqualTo("OPEN");
        assertThat(first.get("attempts").asInt()).isEqualTo(2);
        assertThat(first.get("nextAttemptAt").asString()).isEqualTo("2026-12-17T00:10:00Z");
        assertThat(first.get("lastAttemptAt").asString()).isEqualTo("2026-12-17T00:10:00Z");
        assertThat(first.get("lastDetail").asString()).isEqualTo("A: ④ 기다림");
        assertThat(first.get("openedAt").asString()).isEqualTo("2026-12-17T00:10:00Z");
        assertThat(first.get("finishedAt").isNull()).isTrue();
        assertThat(list.get("items").get(1).get("finishedAt").asString()).isEqualTo("2026-12-17T00:10:00Z");
        assertThat(json("/days?status=DONE").get("items").get(0).get("businessDate").asString())
                .isEqualTo("2026-12-15");
        assertThat(json("/days?from=2026-12-16&to=2026-12-16").get("totalElements").asLong()).isEqualTo(1);
        assertThat(json("/days?page=1&size=1").get("items").get(0).get("businessDate").asString())
                .isEqualTo("2026-12-15");

        JsonNode detail = json("/days/" + DAY);
        assertThat(detail.get("day")).isEqualTo(first);
        assertThat(detail.get("submitDeadline").asString()).isEqualTo("2026-12-17T15:00:00Z");
        assertThat(detail.get("submitDeadlinePassed").asBoolean()).isFalse();
        Map<String, List<ChainRules.StepView>> expected = planner.steps(DAY);
        assertThat(detail.get("providers").size()).isEqualTo(2);
        for (JsonNode provider : detail.get("providers")) {
            List<ChainRules.StepView> steps = expected.get(provider.get("provider").asString());
            assertThat(provider.get("steps").size()).isEqualTo(steps.size());
            for (int i = 0; i < steps.size(); i++) {
                JsonNode step = provider.get("steps").get(i);
                assertThat(step.get("step").asString()).isEqualTo(steps.get(i).step().name());
                assertThat(step.get("state").asString()).isEqualTo(steps.get(i).state().name());
                assertThat(step.get("cause").isNull() ? null : step.get("cause").asString())
                        .isEqualTo(steps.get(i).cause());
            }
        }
        assertThat(detail.get("providers").get(0).get("provider").asString()).isEqualTo("A");
        assertThat(detail.get("providers").get(0).get("steps").get(2).get("state").asString()).isEqualTo("DONE");
        assertThat(detail.get("unmet").valueStream().map(JsonNode::asString).toList())
                .contains("NO_RECONCILE_OF_DATE");
        assertThat(detail.get("prepared").isNull()).isTrue();
        // 지급 예정만 있고 매입 결과가 없는 그룹은 후보이지만 제외된다
        assertThat(detail.get("candidates").asInt()).isEqualTo(1);
        assertThat(detail.get("included").asInt()).isZero();
        assertThat(detail.get("excluded").asInt()).isEqualTo(1);
        assertThat(detail.get("pendingAdjustments").asInt()).isZero();

        assertThat(rows("settlement_schedule_day", "business_date")).isEqualTo(daysBefore);
        assertThat(rows("settlement_job_run", "id")).isEqualTo(runsBefore);

        SettlementRun prepared = settlementRuns.save(
                SettlementRun.prepare(DAY.minusDays(1), 1, "1", "ops", "테스트", testTime.now()));
        JsonNode withPrepared = json("/days/" + DAY);
        assertThat(withPrepared.get("prepared").get("settlementRunId").asLong()).isEqualTo(prepared.id());
        assertThat(withPrepared.get("prepared").get("businessDate").asString()).isEqualTo("2026-12-15");
        assertThat(withPrepared.get("candidates").asInt()).isZero();
    }

    @Test
    void unknownDayIs404AndEmptyScheduleIsEmptyList() throws Exception {
        JsonNode list = json("/days");
        assertThat(list.get("items").size()).isZero();
        assertThat(list.get("totalElements").asLong()).isZero();
        query("/days/2026-12-16").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCHEDULE_DAY_NOT_FOUND"));
    }

    @Test
    void scheduleDayQueriesRejectMalformedParameters() throws Exception {
        for (String path : List.of("/days?from=2026-12-16&to=2026-12-15", "/days?from=2026-13-01", "/days?to=2026-13-01",
                "/days?from=2026-1-1", "/days?from=", "/days?to=", "/days?status=", "/days?status=RUNNING",
                "/days?status=open", "/days?page=-1", "/days?size=0", "/days?size=101", "/days?page=",
                "/days?page=abc", "/days?page=2147483647&size=100", "/days/2026-13-01", "/days/abc",
                "/days/1000-01-01")) {
            query(path).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        query("/days?size=100&from=2026-12-16&to=2026-12-16&status=OPEN").andExpect(status().isOk());
    }

    @Test
    void scheduleQueriesRequireOperatorAuthentication() throws Exception {
        mockMvc.perform(get(BASE + "/days")).andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE + "/days/2026-12-16")).andExpect(status().isUnauthorized());
    }
}

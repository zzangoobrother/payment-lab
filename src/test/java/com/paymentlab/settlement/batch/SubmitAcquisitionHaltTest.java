package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.application.AcquisitionRequestCreator;
import com.paymentlab.settlement.application.AcquisitionSubmitHaltedException;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestGatewayFaults;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 연속 무응답에서 멈추는 청구 작업과 전송 순서(4d 설계 5.5, HL-1~HL-7). */
@TestPropertySource(properties = "settlement.submit.halt-after-unresponsive=3")
class SubmitAcquisitionHaltTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    SubmitAcquisitionJob job;
    @Autowired
    AcquisitionRequestCreator creator;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    JsonMapper jsonMapper;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SettlementHooks hooks;

    /** 결제를 만들고 청구까지 만든 뒤, 보내는 순서(청구 id 순)의 requestId를 돌려준다. */
    private List<String> createRequests(String orderPrefix, int size) {
        for (int i = 0; i < size; i++) {
            paidPayment(orderPrefix + "-" + i);
        }
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트"),
                run -> creator.create("A", DAY, run));
        List<String> ids = jdbcTemplate.queryForList(
                "SELECT request_id FROM acquisition_request WHERE status = 'CREATED' ORDER BY id", String.class);
        assertThat(ids).hasSize(size);
        return ids;
    }

    private JobRunSummary submit() {
        return job.run(DAY, "A", "ops", "테스트");
    }

    private void assertHalted() {
        assertThatThrownBy(this::submit).isInstanceOf(AcquisitionSubmitHaltedException.class);
    }

    private void neverReaches(List<String> requestIds) {
        Set<String> ids = Set.copyOf(requestIds);
        TestGatewayFaults.neverReaches(settlementGateway, submission -> ids.contains(submission.requestId()));
    }

    private void garbles(List<String> requestIds) {
        Set<String> ids = Set.copyOf(requestIds);
        TestGatewayFaults.garbles(settlementGateway, submission -> ids.contains(submission.requestId()));
    }

    private String statusOf(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM acquisition_request WHERE request_id = ?", String.class, requestId);
    }

    private int submitCountOf(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT submit_count FROM acquisition_request WHERE request_id = ?", Integer.class, requestId);
    }

    private void assertRequests(List<String> requestIds, String status, int submitCount) {
        for (String requestId : requestIds) {
            assertThat(statusOf(requestId)).as(requestId).isEqualTo(status);
            assertThat(submitCountOf(requestId)).as(requestId).isEqualTo(submitCount);
        }
    }

    /** 지금까지 게이트웨이에 보낸 requestId를 순서대로 돌려준다. */
    private List<String> sentIds() {
        ArgumentCaptor<AcquisitionSubmission> captor = ArgumentCaptor.forClass(AcquisitionSubmission.class);
        verify(settlementGateway, atLeast(0)).submit(captor.capture());
        return captor.getAllValues().stream().map(AcquisitionSubmission::requestId).toList();
    }

    private Map<String, Object> lastRun() {
        return jdbcTemplate.queryForMap(
                "SELECT status, failure_code, failure_detail, summary FROM settlement_job_run ORDER BY id DESC LIMIT 1");
    }

    @Test
    void haltsAfterThreeConsecutiveUnresponsiveRequests() {
        List<String> ids = createRequests("O", 6);
        neverReaches(ids);

        assertHalted();

        Map<String, Object> run = lastRun();
        assertThat(run.get("status")).isEqualTo("FAILED");
        assertThat(run.get("failure_code")).isEqualTo("SETTLEMENT_PROVIDER_UNRESPONSIVE");
        assertThat(run.get("failure_detail")).isNull();
        JsonNode summary = jsonMapper.readTree((String) run.get("summary"));
        assertThat(summary.get("unknown").asLong()).isEqualTo(3);
        verify(settlementGateway, times(3)).submit(any());
        assertRequests(ids.subList(0, 3), "UNKNOWN", 1);
        assertRequests(ids.subList(3, 6), "CREATED", 0);
    }

    @Test
    void acceptedRequestBetweenUnresponsiveOnesResetsTheCount() {
        List<String> ids = createRequests("O", 5);
        neverReaches(List.of(ids.get(0), ids.get(1), ids.get(3), ids.get(4)));

        JobRunSummary summary = submit();

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).containsEntry("unknown", 4L).containsEntry("accepted", 1L);
        assertThat(statusOf(ids.get(2))).isEqualTo("ACCEPTED");
    }

    @Test
    void rerunAfterRecoverySendsUnsentFirstThenResendsWithSameRequestId() {
        List<String> ids = createRequests("O", 6);
        neverReaches(ids);
        assertHalted();
        assertThat(sentIds()).containsExactlyElementsOf(ids.subList(0, 3));
        TestGatewayFaults.heal(settlementGateway);

        JobRunSummary summary = submit();

        assertThat(summary.counts()).containsEntry("accepted", 6L);
        assertRequests(ids.subList(0, 3), "ACCEPTED", 2);
        assertRequests(ids.subList(3, 6), "ACCEPTED", 1);
        // 보낸 적 없는 3건을 id 순으로 먼저, 그 뒤에 앞의 3건을 같은 requestId로 다시 보낸다
        assertThat(sentIds()).containsExactly(ids.get(3), ids.get(4), ids.get(5), ids.get(0), ids.get(1), ids.get(2));
    }

    @Test
    void requestNotSentNeitherCountsNorResets() {
        List<String> ids = createRequests("O", 5);
        neverReaches(List.of(ids.get(0), ids.get(1), ids.get(3)));
        // 전송 대상을 고른 뒤에 셋째 청구가 확정돼 보내지 않게 된다
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE acquisition_request SET status = 'ACCEPTED' WHERE request_id = ?",
                    ids.get(2));
            return null;
        }).when(hooks).afterSubmitCommitted(anyLong());

        assertHalted();

        assertThat(sentIds()).containsExactly(ids.get(0), ids.get(1), ids.get(3));
        assertThat(submitCountOf(ids.get(2))).isZero();
        assertRequests(ids.subList(4, 5), "CREATED", 0);
    }

    @Test
    void garbledResponsesDoNotHaltAndResetTheCount() {
        List<String> first = createRequests("O", 4);
        garbles(first);

        JobRunSummary garbled = submit();

        assertThat(garbled.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(garbled.counts()).containsEntry("unknown", 4L);

        TestGatewayFaults.heal(settlementGateway);
        assertThat(submit().counts()).containsEntry("accepted", 4L);
        List<String> ids = createRequests("P", 5);
        neverReaches(List.of(ids.get(0), ids.get(1), ids.get(3), ids.get(4)));
        garbles(List.of(ids.get(2)));

        JobRunSummary mixed = submit();

        assertThat(mixed.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(mixed.counts()).containsEntry("unknown", 5L);
        assertThat(ids).allSatisfy(requestId -> assertThat(submitCountOf(requestId)).isEqualTo(1));
    }

    @Test
    void unresponsiveHeadDoesNotStarveLaterRequests() {
        List<String> ids = createRequests("O", 6);
        neverReaches(ids.subList(0, 3));

        assertHalted();

        assertRequests(ids.subList(0, 3), "UNKNOWN", 1);
        assertRequests(ids.subList(3, 6), "CREATED", 0);

        assertHalted();

        assertRequests(ids.subList(3, 6), "ACCEPTED", 1);
        assertRequests(ids.subList(0, 3), "UNKNOWN", 2);
    }

    @Test
    void resendOrderRotatesByLastSubmissionTime() {
        List<String> ids = createRequests("O", 6);
        garbles(ids);
        assertThat(submit().counts()).containsEntry("unknown", 6L);
        TestGatewayFaults.heal(settlementGateway);
        neverReaches(ids.subList(0, 3));

        // 대조: 시계를 옮기지 않으면 마지막 전송 시각이 모두 같아 몇 번을 돌려도 id 순이다
        assertHalted();
        assertHalted();

        assertRequests(ids.subList(0, 3), "UNKNOWN", 3);
        assertRequests(ids.subList(3, 6), "UNKNOWN", 1);

        testTime.advance(Duration.ofMinutes(1));
        assertHalted();

        assertRequests(ids.subList(0, 3), "UNKNOWN", 4);
        assertRequests(ids.subList(3, 6), "UNKNOWN", 1);

        testTime.advance(Duration.ofMinutes(1));
        assertHalted();

        // 닿지 못했던 3건을 먼저 보내 확정한 뒤 앞의 3건에서 다시 멈춘다
        assertRequests(ids.subList(3, 6), "ACCEPTED", 2);
        assertRequests(ids.subList(0, 3), "UNKNOWN", 5);
    }
}

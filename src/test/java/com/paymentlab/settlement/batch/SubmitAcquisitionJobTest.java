package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 매입 청구 작업(SUBMIT_ACQUISITION)의 생성·전송 순서, 요약, 배타를 검증한다. */
class SubmitAcquisitionJobTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** 기본 read timeout(2초)보다 긴 Mock 응답 지연. */
    private static final long LOST_RESPONSE_MILLIS = 3_000;

    @Autowired
    SubmitAcquisitionJob job;
    @Autowired
    CancelService cancelService;
    @MockitoSpyBean
    SettlementHooks hooks;

    private static Map<String, Long> counts(long created, long netted, long deferred, long accepted, long rejected,
            long unknown) {
        return Map.of("created", created, "netted", netted, "deferred", deferred, "accepted", accepted,
                "rejected", rejected, "unknown", unknown);
    }

    private JobRunSummary run(LocalDate businessDate) {
        return job.run(businessDate, "A", "ops", "테스트");
    }

    private long entryId(long paymentId, String action) {
        return count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = ? AND e.attempt_id IS NOT NULL""", paymentId, action);
    }

    private String status(long paymentId, String action) {
        return jdbcTemplate.queryForObject("SELECT status FROM acquisition_request WHERE payment_entry_id = ?",
                String.class, entryId(paymentId, action));
    }

    private void loseResponseOf(long paymentId) {
        mockGateway.armAcquisitionFault("ACQ-" + entryId(paymentId, "AUTHORIZE"), "DELAY_RESPONSE",
                LOST_RESPONSE_MILLIS);
    }

    @Test
    void jobCreatesThenSubmitsAndSummarizes() {
        long first = paidPayment("O-1");
        long second = paidPayment("O-2");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary summary = run(DAY);

        assertThat(summary.jobType()).isEqualTo(JobType.SUBMIT_ACQUISITION);
        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.scope()).isEqualTo("A");
        assertThat(summary.counts()).isEqualTo(counts(2, 0, 0, 2, 0, 0));
        assertThat(status(first, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(status(second, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject("SELECT summary FROM settlement_job_run WHERE id = ?", String.class,
                summary.runId())).contains("\"accepted\"");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void olderUnknownRequestsAreResent() {
        long paymentId = paidPayment("O-1");
        loseResponseOf(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        JobRunSummary first = run(DAY);
        // UNKNOWN이 남아도 작업은 성공이다
        assertThat(first.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(first.counts()).isEqualTo(counts(1, 0, 0, 0, 0, 1));
        testTime.advance(Duration.ofDays(1));

        assertThat(run(DAY.plusDays(1)).counts()).isEqualTo(counts(0, 0, 0, 1, 0, 0));

        assertThat(status(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject("SELECT business_date FROM acquisition_request", LocalDate.class))
                .isEqualTo(DAY);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void refundIsCreatedInTheRunAfterPurchaseIsConfirmed() {
        long paymentId = paidPayment("O-1");
        loseResponseOf(paymentId);
        run(DAY);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-" + paymentId, paymentId));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(run(DAY).counts()).isEqualTo(counts(0, 0, 1, 1, 0, 0));
        assertThat(status(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");

        assertThat(run(DAY).counts()).isEqualTo(counts(1, 0, 0, 1, 0, 0));
        assertThat(status(paymentId, "CANCEL")).isEqualTo("ACCEPTED");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void sameProviderJobsAreExclusiveAcrossDates() {
        paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            assertThatThrownBy(() -> run(DAY.minusDays(1))).isInstanceOf(SettlementJobRunningException.class);
            assertThatThrownBy(() -> run(DAY.plusDays(1))).isInstanceOf(SettlementJobRunningException.class);
            // 다른 결제사는 함께 돌 수 있다
            assertThat(job.run(DAY, "B", "ops", "테스트").status()).isEqualTo(JobRunStatus.SUCCEEDED);
            checked.set(true);
            return null;
        }).when(hooks).afterSubmitCommitted(anyLong());

        run(DAY);

        assertThat(checked).isTrue();
        assertThat(jdbcTemplate.queryForList("SELECT scope FROM settlement_job_run ORDER BY id", String.class))
                .isEqualTo(List.of("A", "B"));
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }
}

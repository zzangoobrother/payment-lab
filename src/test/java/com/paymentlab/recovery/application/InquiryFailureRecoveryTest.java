package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

/** 조회 실패를 응답 없음과 믿을 수 없는 답으로 나눠 저장하고, 응답 없음 뒤의 첫 답은 간격을 처음부터 센다(설계 5.2, 5.5). */
class InquiryFailureRecoveryTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    CancelPreparation cancelPreparation;

    /** 지정한 시간이 지난 뒤 작업 하나를 처리한다. */
    private void runAfter(Duration wait) {
        testTime.advance(wait);
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
    }

    /** 저장된 결과와 횟수, 그리고 다음 조회 시각(작업과 Attempt가 같아야 한다)이 지금부터 delay 뒤인지 확인한다. */
    private void assertRescheduled(long attemptId, String outcome, int retryCount, Duration delay) {
        Map<String, Object> task = taskRow(attemptId);
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo(outcome);
        assertThat(task.get("retry_count")).isEqualTo(retryCount);
        LocalDateTime expected = LocalDateTime.ofInstant(testTime.now().plus(delay), ZoneOffset.UTC);
        assertThat(task.get("next_run_at")).isEqualTo(expected);
        assertThat(jdbcTemplate.queryForObject("SELECT next_check_at FROM payment_attempt WHERE id = ?",
                LocalDateTime.class, attemptId)).isEqualTo(expected);
    }

    private void stubNoResponse() {
        stubInquiry(new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
    }

    private void stubCancellationInquiry(CancellationInquiryResult result) {
        doReturn(result).when(gateway).inquireCancellation(any());
    }

    private long prepareCancelAttempt(String orderRef) {
        long paymentId = paidPayment(orderRef);
        return cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "C-" + orderRef, paymentId))
                .cancelAttemptId();
    }

    @Test
    void noResponseIsStoredSeparately() {
        Sending s = prepareSending("O-1", "token");
        stubNoResponse();

        runAfter(Duration.ofSeconds(10));
        assertRescheduled(s.attemptId(), "NO_RESPONSE", 1, Duration.ofSeconds(15));
        runAfter(Duration.ofSeconds(15));
        assertRescheduled(s.attemptId(), "NO_RESPONSE", 2, Duration.ofSeconds(60));

        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
    }

    @Test
    void untrustedAnswerStaysInquiryFailed() {
        Sending s = prepareSending("O-1", "token");
        stubInquiry(new InquiryResult.Failed("MALFORMED_BODY"));

        runAfter(Duration.ofSeconds(10));
        assertRescheduled(s.attemptId(), "INQUIRY_FAILED", 1, Duration.ofSeconds(15));
        runAfter(Duration.ofSeconds(15));
        assertRescheduled(s.attemptId(), "INQUIRY_FAILED", 2, Duration.ofSeconds(60));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOT_FOUND", "PENDING"})
    void firstAnswerAfterOutageIsRecheckedIn15Seconds(String outcome) {
        Sending s = prepareSending("O-1", "token");
        stubNoResponse();
        runAfter(Duration.ofSeconds(10));
        runAfter(Duration.ofSeconds(15));
        runAfter(Duration.ofSeconds(60));
        assertRescheduled(s.attemptId(), "NO_RESPONSE", 3, Duration.ofSeconds(300));

        stubInquiry("PENDING".equals(outcome) ? new InquiryResult.Pending() : new InquiryResult.NotFound());
        runAfter(Duration.ofSeconds(300));
        assertRescheduled(s.attemptId(), outcome, 1, Duration.ofSeconds(15));

        // 그다음 간격은 원래 표를 따른다
        runAfter(Duration.ofSeconds(15));
        assertRescheduled(s.attemptId(), outcome, 2, Duration.ofSeconds(60));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOT_FOUND", "PENDING"})
    void cancellationInquiryFollowsTheSameRules(String outcome) {
        long attemptId = prepareCancelAttempt("O-1");
        stubCancellationInquiry(
                new CancellationInquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        runAfter(Duration.ofSeconds(10));
        assertRescheduled(attemptId, "NO_RESPONSE", 1, Duration.ofSeconds(15));
        runAfter(Duration.ofSeconds(15));
        runAfter(Duration.ofSeconds(60));
        assertRescheduled(attemptId, "NO_RESPONSE", 3, Duration.ofSeconds(300));

        stubCancellationInquiry("PENDING".equals(outcome) ? new CancellationInquiryResult.Pending()
                : new CancellationInquiryResult.NotFound());
        runAfter(Duration.ofSeconds(300));
        assertRescheduled(attemptId, outcome, 1, Duration.ofSeconds(15));

        stubCancellationInquiry(new CancellationInquiryResult.Failed("MALFORMED_BODY"));
        runAfter(Duration.ofSeconds(15));
        assertRescheduled(attemptId, "INQUIRY_FAILED", 2, Duration.ofSeconds(60));
    }
}

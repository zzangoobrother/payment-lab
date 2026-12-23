package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.CancelResult;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** 보상 시도 상한을 1로 낮추면 첫 확정 미처리에서 바로 격리한다. */
@TestPropertySource(properties = "payment.compensation.max-attempts=1")
class CompensationSingleAttemptTest extends CompensationScenarios {

    @Test
    void maxAttemptsOneParksAfterFirstNotProcessed() {
        Started s = startCompensation("P-7c");
        doReturn(new CancelResult.Unknown("test")).when(gateway).cancel(any());
        worker.runOnce(OWNER);
        testTime.advance(Duration.ofMinutes(6));

        worker.runOnce(OWNER);

        assertThat(attemptStatus(s.attemptId())).isEqualTo("NOT_SENT");
        assertThat(cancelAttemptIds()).containsExactly(s.attemptId());
        Map<String, Object> inquiry = task(s.attemptId(), INQUIRE);
        assertThat(inquiry.get("state")).isEqualTo("PARKED");
        assertThat(inquiry.get("last_outcome")).isEqualTo("COMPENSATION_EXHAUSTED");
        assertThat(taskCount(SEND)).isEqualTo(1);
        testTime.advance(Duration.ofHours(1));
        assertThat(worker.runOnce(OWNER)).isZero();
        verify(gateway).cancel(any());
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        assertPointRowsUnchanged(s);
    }
}

package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.recovery.domain.RecoveryTask;
import org.junit.jupiter.api.Test;

/** payment 쪽 작업 유형 상수가 recovery 도메인의 값과 어긋나지 않게 고정한다. */
class RecoverySchedulingTaskTypeTest {

    @Test
    void taskTypeConstantsMatchRecoveryDomain() {
        assertThat(RecoveryScheduling.INQUIRE_AUTHORIZATION).isEqualTo(RecoveryTask.INQUIRE_AUTHORIZATION);
        assertThat(RecoveryScheduling.INQUIRE_CANCELLATION).isEqualTo(RecoveryTask.INQUIRE_CANCELLATION);
        assertThat(RecoveryScheduling.SEND_COMPENSATION_CANCEL).isEqualTo(RecoveryTask.SEND_COMPENSATION_CANCEL);
    }
}

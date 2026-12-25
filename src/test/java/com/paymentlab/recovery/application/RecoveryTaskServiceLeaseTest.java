package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.InquiryTaskLease;
import com.paymentlab.payment.application.InquiryTaskState;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentPreparation;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** lockInquiryLease가 작업 행의 상태와 lease를 함께 돌려주는지 검증한다. */
class RecoveryTaskServiceLeaseTest extends IntegrationTest {

    @Autowired
    RecoveryScheduling recovery;
    @Autowired
    PaymentPreparation preparation;
    @Autowired
    PlatformTransactionManager transactionManager;

    private InquiryTaskLease lease(long attemptId) {
        return new TransactionTemplate(transactionManager).execute(
                status -> recovery.lockInquiryLease(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION));
    }

    private long newAttempt() {
        testOrders.create("O-LEASE", Channel.ONLINE, 80_000);
        PreparedPayment prepared = preparation.prepareAndClaim(new PayCommand(TestCallers.MEMBER,
                "K-LEASE", "O-LEASE", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve"));
        return prepared.attemptId();
    }

    @Test
    void lockInquiryLeaseReturnsStateAndLease() {
        long attemptId = newAttempt();

        // 선점 전에는 lease가 없다
        InquiryTaskLease before = lease(attemptId);
        assertThat(before.state()).isEqualTo(InquiryTaskState.PENDING);
        assertThat(before.leaseUntil()).isNull();

        // 선점 후에는 leaseUntil이 보인다
        Instant leaseUntil = testTime.now().plusSeconds(30);
        jdbcTemplate.update("UPDATE recovery_task SET lease_owner = 'w', lease_until = ? WHERE attempt_id = ?",
                LocalDateTime.ofInstant(leaseUntil, ZoneOffset.UTC), attemptId);
        InquiryTaskLease claimed = lease(attemptId);
        assertThat(claimed.state()).isEqualTo(InquiryTaskState.PENDING);
        assertThat(claimed.leaseUntil()).isEqualTo(leaseUntil);

        // PARKED·DONE 상태도 그대로 돌려준다
        jdbcTemplate.update("UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3, "
                + "last_failure = 'APPLY_ROLLBACK' WHERE attempt_id = ?", attemptId);
        assertThat(lease(attemptId).state()).isEqualTo(InquiryTaskState.PARKED);
        jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE attempt_id = ?", attemptId);
        assertThat(lease(attemptId).state()).isEqualTo(InquiryTaskState.DONE);
    }
}

package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 결과 반영 공용 로직의 근거·상태 짝과 LEGACY 거부를 DB까지 확인한다. */
class AttemptResultApplierIntegrationTest extends IntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:07Z");

    @Autowired
    AttemptResultApplier applier;
    @Autowired
    PaymentPreparation preparation;
    @Autowired
    PaymentRepository payments;
    @Autowired
    PaymentLegRepository legs;
    @Autowired
    PaymentAttemptRepository attempts;
    @Autowired
    PlatformTransactionManager transactionManager;

    private interface Action {
        void apply(Payment payment, PaymentLeg leg, PaymentAttempt attempt);
    }

    private long prepare() {
        testOrders.create("O-1001", Channel.ONLINE, 80_000);
        return preparation.prepareAndClaim(new PayCommand("K-1", "O-1001", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "token")).attemptId();
    }

    /** 호출자가 Payment -> Leg -> Attempt 순서로 잠근 상태를 재현한다. */
    private void inLockedTransaction(long attemptId, Action action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            long legId = attempts.findLegIdById(attemptId).orElseThrow();
            long paymentId = legs.findPaymentIdById(legId).orElseThrow();
            Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
            PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
            PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();
            action.apply(payment, leg, attempt);
        });
    }

    private String states() {
        return jdbcTemplate.queryForObject("""
                SELECT CONCAT(p.status, '/', l.status, '/', a.status) FROM payment p
                JOIN payment_leg l ON l.payment_id = p.id JOIN payment_attempt a ON a.leg_id = l.id""",
                String.class);
    }

    @Test
    void approveMarksAttemptSucceededLegApprovedPaymentPaidWithEntry() {
        long attemptId = prepare();

        inLockedTransaction(attemptId, (p, l, a) -> applier.approve(p, l, a, "A-1", NOW));

        assertThat(states()).isEqualTo("PAID/APPROVED/SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_entry", Long.class)).isEqualTo(1);
    }

    @Test
    void declinePairsGatewayDeclinedWithRejected() {
        long attemptId = prepare();

        inLockedTransaction(attemptId, (p, l, a) -> applier.decline(p, l, a, NOW));

        assertThat(states()).isEqualTo("FAILED/FAILED/REJECTED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_entry", Long.class)).isZero();
    }

    @Test
    void notSentPairsConfirmedNotProcessedWithNotSent() {
        long attemptId = prepare();

        inLockedTransaction(attemptId, (p, l, a) -> applier.notSent(p, l, a, NOW));

        assertThat(states()).isEqualTo("FAILED/FAILED/NOT_SENT");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_entry", Long.class)).isZero();
    }

    @Test
    void notSentOnLegacyAttemptIsRejectedWithoutStateChange() {
        long attemptId = prepare();
        jdbcTemplate.update("UPDATE payment_attempt SET gateway_contract = 'LEGACY' WHERE id = ?", attemptId);

        assertThatThrownBy(() -> inLockedTransaction(attemptId, (p, l, a) -> applier.notSent(p, l, a, NOW)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(states()).isEqualTo("PROCESSING/PROCESSING/SENDING");
    }

    @Test
    void unresolvedMovesSendingToUnknownThenOnlyReschedules() {
        long attemptId = prepare();
        Instant first = NOW.plusSeconds(5);
        Instant second = NOW.plusSeconds(20);

        inLockedTransaction(attemptId, (p, l, a) -> applier.unresolved(p, l, a, first, NOW));
        assertThat(states()).isEqualTo("UNKNOWN/UNKNOWN/UNKNOWN");
        assertThat(attempts.findById(attemptId).orElseThrow().nextCheckAt()).isEqualTo(first);

        inLockedTransaction(attemptId, (p, l, a) -> applier.unresolved(p, l, a, second, NOW.plusSeconds(15)));
        assertThat(states()).isEqualTo("UNKNOWN/UNKNOWN/UNKNOWN");
        assertThat(attempts.findById(attemptId).orElseThrow().nextCheckAt()).isEqualTo(second);
    }
}

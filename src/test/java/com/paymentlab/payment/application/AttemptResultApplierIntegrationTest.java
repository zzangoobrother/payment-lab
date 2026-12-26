package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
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
        return preparation.prepareAndClaim(new PayCommand(TestCallers.MEMBER, "K-1", "O-1001", Channel.ONLINE,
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

    // ---- 트랜잭션 필수(MANDATORY) ----

    private record Loaded(Payment payment, PaymentLeg leg, PaymentAttempt attempt) {
    }

    /** 테스트 자체에는 트랜잭션이 없다. 읽기 전용 조회 후 분리된 객체를 돌려준다. */
    private Loaded loadOutsideTransaction(long attemptId) {
        PaymentAttempt attempt = attempts.findById(attemptId).orElseThrow();
        PaymentLeg leg = legs.findById(attempt.legId()).orElseThrow();
        Payment payment = payments.findById(leg.paymentId()).orElseThrow();
        return new Loaded(payment, leg, attempt);
    }

    private void assertNoTransactionRejected(Action action) {
        long attemptId = prepare();
        Loaded loaded = loadOutsideTransaction(attemptId);

        assertThatThrownBy(() -> action.apply(loaded.payment(), loaded.leg(), loaded.attempt()))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_entry", Long.class)).isZero();
        assertThat(states()).isEqualTo("PROCESSING/PROCESSING/SENDING");
        assertUntouched(loaded.payment(), loaded.leg(), loaded.attempt());
    }

    private static void assertUntouched(Payment payment, PaymentLeg leg, PaymentAttempt attempt) {
        assertThat(payment.status()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(leg.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SENDING);
    }

    @Test
    void approveOutsideTransactionIsRejected() {
        assertNoTransactionRejected((p, l, a) -> applier.approve(p, l, a, "A-1", NOW));
    }

    @Test
    void declineOutsideTransactionIsRejected() {
        assertNoTransactionRejected((p, l, a) -> applier.decline(p, l, a, NOW));
    }

    @Test
    void notSentOutsideTransactionIsRejected() {
        assertNoTransactionRejected((p, l, a) -> applier.notSent(p, l, a, NOW));
    }

    @Test
    void unresolvedOutsideTransactionIsRejected() {
        assertNoTransactionRejected((p, l, a) -> applier.unresolved(p, l, a, NOW.plusSeconds(5), NOW));
    }

    // ---- 소속·활성 Attempt 검증 ----

    private long prepareSecond() {
        testOrders.create("O-1002", Channel.ONLINE, 80_000);
        return preparation.prepareAndClaim(new PayCommand(TestCallers.MEMBER, "K-2", "O-1002", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "token")).attemptId();
    }

    private Loaded load(long attemptId) {
        long legId = attempts.findLegIdById(attemptId).orElseThrow();
        long paymentId = legs.findPaymentIdById(legId).orElseThrow();
        return new Loaded(payments.findForUpdateById(paymentId).orElseThrow(),
                legs.findForUpdateById(legId).orElseThrow(), attempts.findForUpdateById(attemptId).orElseThrow());
    }

    /** 어긋난 조합을 넘기면 IllegalStateException이고, 전달한 객체에도 선행 변경이 없어야 한다. */
    private void assertMismatchRejected(MismatchAction action) {
        long firstAttemptId = prepare();
        long secondAttemptId = prepareSecond();
        // 첫 Leg에 활성이 아닌 두 번째 Attempt를 만든다
        long firstLegId = attempts.findLegIdById(firstAttemptId).orElseThrow();
        jdbcTemplate.update("""
                INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,
                    amount, status, lease_until, gateway_contract, version, created_at, updated_at)
                VALUES (?, 'AUTHORIZE', 2, 'A', 'stale-request', 80000, 'SENDING', NOW(6), 'WINDOWED', 0,
                    NOW(6), NOW(6))""", firstLegId);
        long inactiveAttemptId = jdbcTemplate.queryForObject(
                "SELECT id FROM payment_attempt WHERE merchant_request_id = 'stale-request'", Long.class);

        // 프록시를 통과한 예외가 바깥 트랜잭션을 rollback-only로 표시하므로 커밋 시점에 UnexpectedRollbackException이 난다
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            Loaded first = load(firstAttemptId);
            Loaded second = load(secondAttemptId);
            PaymentAttempt inactive = attempts.findForUpdateById(inactiveAttemptId).orElseThrow();
            Loaded all = new Loaded(first.payment(), first.leg(), first.attempt());
            assertThatThrownBy(() -> action.apply(applier, all, second, inactive))
                    .isInstanceOf(IllegalStateException.class);
            assertUntouched(first.payment(), first.leg(), first.attempt());
            assertUntouched(second.payment(), second.leg(), second.attempt());
            assertThat(inactive.status()).isEqualTo(AttemptStatus.SENDING);
        })).isInstanceOf(UnexpectedRollbackException.class);

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_entry", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment WHERE status = 'PROCESSING'", Long.class)).isEqualTo(2);
    }

    private interface MismatchAction {
        void apply(AttemptResultApplier applier, Loaded first, Loaded second, PaymentAttempt inactive);
    }

    @Test
    void declineWithAttemptOfAnotherPaymentIsRejected() {
        assertMismatchRejected((applier, first, second, inactive) ->
                applier.decline(first.payment(), first.leg(), second.attempt(), NOW));
    }

    @Test
    void notSentWithInactiveAttemptIsRejected() {
        assertMismatchRejected((applier, first, second, inactive) ->
                applier.notSent(first.payment(), first.leg(), inactive, NOW));
    }

    @Test
    void unresolvedWithLegOfAnotherPaymentIsRejected() {
        assertMismatchRejected((applier, first, second, inactive) ->
                applier.unresolved(first.payment(), second.leg(), first.attempt(), NOW.plusSeconds(5), NOW));
    }

    @Test
    void approveWithAttemptOfAnotherPaymentIsRejected() {
        assertMismatchRejected((applier, first, second, inactive) ->
                applier.approve(first.payment(), first.leg(), second.attempt(), "A-1", NOW));
    }
}

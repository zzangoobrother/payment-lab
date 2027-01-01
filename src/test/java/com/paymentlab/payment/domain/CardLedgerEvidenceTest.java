package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 카드 Attempt와 원장 사이의 근거 검사. */
class CardLedgerEvidenceTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final String APPROVE = "승인 근거 불일치(I-02): ";
    private static final String CANCEL = "취소 근거 불일치(I-03): ";

    private static <T> T withId(T entity, long id) {
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private static PaymentAttempt sending(long legId, long id, long amount) {
        return withId(PaymentAttempt.authorizeSending(legId, 1, "MOCKPG", "mr-1", Money.won(amount),
                "2026-12-20.1", NOW), id);
    }

    private static PaymentAttempt succeeded(long legId, long id, long amount, String txId) {
        PaymentAttempt attempt = sending(legId, id, amount);
        attempt.markSucceeded(txId, NOW);
        return attempt;
    }

    private static PaymentAttempt cancelSucceeded(long legId, long id, long amount, String txId) {
        PaymentAttempt attempt = withId(
                PaymentAttempt.cancelSending(legId, 2, "MOCKPG", "mr-c", Money.won(amount), NOW), id);
        attempt.markSucceeded(txId, NOW);
        return attempt;
    }

    private static PaymentLeg leg(long amount, Long activeAttemptId) {
        PaymentLeg leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(amount)), 10L);
        if (activeAttemptId != null) {
            leg.assignActiveAttempt(activeAttemptId);
        }
        return leg;
    }

    private static void rejects(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry, String operation,
            String message) {
        String prefix = CardLedgerEvidence.AUTHORIZE.equals(operation) ? APPROVE : CANCEL;
        assertThatThrownBy(() -> CardLedgerEvidence.require(leg, attempt, entry, operation))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(prefix + message);
    }

    @Test
    void cardLedgerEvidenceKeepsAttemptChecks() {
        String op = CardLedgerEvidence.AUTHORIZE;
        PaymentAttempt attempt = succeeded(10L, 100L, 80000, "tx-1");
        PaymentEntry entry = PaymentEntry.authorized(attempt, NOW);
        assertThatCode(() -> CardLedgerEvidence.require(leg(80000, 100L), attempt, entry, op))
                .doesNotThrowAnyException();

        rejects(leg(80000, 555L), attempt, entry, op, "활성 Attempt가 일치하지 않습니다");
        rejects(leg(80000, null), attempt, entry, op, "활성 Attempt가 일치하지 않습니다");
        rejects(leg(80000, 100L), succeeded(11L, 100L, 80000, "tx-1"), entry, op,
                "Attempt가 이 Leg 소속이 아닙니다");
        rejects(leg(80000, 100L), sending(10L, 100L, 80000), entry, op, "Attempt가 SUCCEEDED가 아닙니다");

        PaymentAttempt wrongOperation = succeeded(10L, 100L, 80000, "tx-1");
        ReflectionTestUtils.setField(wrongOperation, "operation", "CANCEL");
        rejects(leg(80000, 100L), wrongOperation, entry, op, "AUTHORIZE Attempt가 아닙니다");

        rejects(leg(80000, 100L), attempt,
                PaymentEntry.canceled(cancelSucceeded(10L, 100L, 80000, "cx-1"), null, NOW), op,
                "AUTHORIZE Entry가 아닙니다");
        rejects(leg(80000, 100L), attempt,
                PaymentEntry.authorized(succeeded(11L, 100L, 80000, "tx-1"), NOW), op,
                "Entry의 Leg가 일치하지 않습니다");
        rejects(leg(80000, 100L), attempt,
                PaymentEntry.authorized(succeeded(10L, 101L, 80000, "tx-1"), NOW), op,
                "Entry의 Attempt가 일치하지 않습니다");
        rejects(leg(80000, 100L), attempt,
                PaymentEntry.authorized(succeeded(10L, 100L, 80000, "tx-other"), NOW), op,
                "Entry의 sourceRef가 Attempt와 다릅니다");

        String amounts = "Leg·Attempt·Entry 금액이 모두 같지 않습니다";
        rejects(leg(70000, 100L), attempt, entry, op, amounts);
        rejects(leg(80000, 100L), succeeded(10L, 100L, 70000, "tx-1"), entry, op, amounts);
        rejects(leg(80000, 100L), attempt,
                PaymentEntry.authorized(succeeded(10L, 100L, 70000, "tx-1"), NOW), op, amounts);
    }

    @Test
    void appliesSameChecksToCancel() {
        String op = CardLedgerEvidence.CANCEL;
        PaymentAttempt attempt = cancelSucceeded(10L, 200L, 80000, "cx-1");
        PaymentEntry entry = PaymentEntry.canceled(attempt, null, NOW);
        assertThatCode(() -> CardLedgerEvidence.require(leg(80000, 200L), attempt, entry, op))
                .doesNotThrowAnyException();

        rejects(leg(80000, 555L), attempt, entry, op, "활성 Attempt가 일치하지 않습니다");
        rejects(leg(80000, 200L), succeeded(10L, 200L, 80000, "cx-1"), entry, op, "CANCEL Attempt가 아닙니다");
        rejects(leg(80000, 200L), attempt,
                PaymentEntry.authorized(succeeded(10L, 200L, 80000, "cx-1"), NOW), op, "CANCEL Entry가 아닙니다");
        rejects(leg(80000, 200L), attempt,
                PaymentEntry.canceled(cancelSucceeded(10L, 201L, 80000, "cx-1"), null, NOW), op,
                "Entry의 Attempt가 일치하지 않습니다");
        rejects(leg(80000, 200L), attempt,
                PaymentEntry.canceled(cancelSucceeded(10L, 200L, 80000, "cx-other"), null, NOW), op,
                "Entry의 sourceRef가 Attempt와 다릅니다");
        rejects(leg(80000, 200L), cancelSucceeded(10L, 200L, 70000, "cx-1"), entry, op,
                "Leg·Attempt·Entry 금액이 모두 같지 않습니다");
    }

    private static void rejectsCancel(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry, long cancelId,
            long share, String message) {
        assertThatThrownBy(() -> CardLedgerEvidence.requireCancel(leg, attempt, entry, cancelId, Money.won(share)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(CANCEL + message);
    }

    /** 취소 건의 확정은 Leg 전액이 아니라 취소 건의 카드 몫과 비교하고, 원장의 취소 건도 본다. */
    @Test
    void requireCancelComparesTheShareAndCancelId() {
        PaymentAttempt attempt = cancelSucceeded(10L, 200L, 30000, "cx-1");
        PaymentEntry entry = PaymentEntry.canceled(attempt, 31L, NOW);
        assertThatCode(() -> CardLedgerEvidence.requireCancel(leg(80000, 200L), attempt, entry, 31L, Money.won(30000)))
                .doesNotThrowAnyException();

        rejectsCancel(leg(80000, 555L), attempt, entry, 31L, 30000, "활성 Attempt가 일치하지 않습니다");
        rejectsCancel(leg(80000, 200L), attempt, entry, 32L, 30000, "Entry의 취소 건이 일치하지 않습니다");
        rejectsCancel(leg(80000, 200L), attempt, PaymentEntry.canceled(attempt, null, NOW), 31L, 30000,
                "Entry의 취소 건이 일치하지 않습니다");
        rejectsCancel(leg(80000, 200L), attempt, entry, 31L, 80000, "Attempt·Entry·몫 금액이 모두 같지 않습니다");
        rejectsCancel(leg(80000, 200L), attempt,
                PaymentEntry.canceled(cancelSucceeded(10L, 200L, 20000, "cx-1"), 31L, NOW), 31L, 30000,
                "Attempt·Entry·몫 금액이 모두 같지 않습니다");
        rejectsCancel(leg(80000, 200L), attempt,
                PaymentEntry.canceled(cancelSucceeded(10L, 201L, 30000, "cx-1"), 31L, NOW), 31L, 30000,
                "Entry의 Attempt가 일치하지 않습니다");
    }
}

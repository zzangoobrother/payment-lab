package com.paymentlab.payment.domain;

/**
 * 카드 Leg의 Attempt와 원장 사이의 근거 검사. 포인트 Leg는 Attempt가 없어 대상이 아니다.
 * Leg의 소속·상태·총액은 {@link Payment}가 검사하므로, 확정 전이를 부르기 전에 함께 통과해야 한다.
 */
public final class CardLedgerEvidence {

    public static final String AUTHORIZE = PaymentAttempt.AUTHORIZE;
    public static final String CANCEL = PaymentAttempt.CANCEL;

    static final String APPROVAL_PREFIX = "승인 근거 불일치(I-02): ";
    static final String CANCEL_PREFIX = "취소 근거 불일치(I-03): ";

    private CardLedgerEvidence() {
    }

    /** operation은 Attempt의 operation과 Entry의 action이 모두 같아야 하는 값이다(AUTHORIZE 또는 CANCEL). */
    public static void require(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry, String operation) {
        if (!AUTHORIZE.equals(operation) && !CANCEL.equals(operation)) {
            throw new IllegalArgumentException("알 수 없는 operation: " + operation);
        }
        String prefix = AUTHORIZE.equals(operation) ? APPROVAL_PREFIX : CANCEL_PREFIX;
        check(sameId(leg.activeAttemptId(), attempt.id()), prefix, "활성 Attempt가 일치하지 않습니다");
        check(sameId(attempt.legId(), leg.id()), prefix, "Attempt가 이 Leg 소속이 아닙니다");
        check(attempt.status() == AttemptStatus.SUCCEEDED, prefix, "Attempt가 SUCCEEDED가 아닙니다");
        check(operation.equals(attempt.operation()), prefix, operation + " Attempt가 아닙니다");
        check(operation.equals(entry.action()), prefix, operation + " Entry가 아닙니다");
        check(sameId(entry.legId(), leg.id()), prefix, "Entry의 Leg가 일치하지 않습니다");
        check(sameId(entry.attemptId(), attempt.id()), prefix, "Entry의 Attempt가 일치하지 않습니다");
        check(entry.sourceRef().equals(attempt.sourceRef()), prefix, "Entry의 sourceRef가 Attempt와 다릅니다");
        check(leg.amount().equals(attempt.amount()) && leg.amount().equals(entry.amount()), prefix,
                "Leg·Attempt·Entry 금액이 모두 같지 않습니다");
    }

    private static void check(boolean condition, String prefix, String message) {
        if (!condition) {
            throw new IllegalStateException(prefix + message);
        }
    }

    /** 두 ID가 모두 존재하고 같을 때만 true. null은 절대 일치로 취급하지 않는다. */
    private static boolean sameId(Long a, Long b) {
        return a != null && a.equals(b);
    }
}

package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.infrastructure.PaymentLegRow;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 결제 조회. 단일 JOIN 쿼리로 Payment와 Leg를 함께 읽어 일관된 스냅샷을 만든다. */
@Service
public class PaymentQuery {

    private final PaymentRepository payments;

    public PaymentQuery(PaymentRepository payments) {
        this.payments = payments;
    }

    /** API의 조회. 호출자의 결제가 아니면 없는 결제와 같은 오류를 낸다. */
    @Transactional(readOnly = true)
    public PaymentView viewOwnedBy(Caller caller, long paymentId) {
        List<PaymentLegRow> rows = rowsOf(paymentId);
        PaymentLegRow head = rows.getFirst();
        if (!caller.owns(head.channel(), head.memberId())) {
            CallerLog.denied("GET", caller, paymentId);
            throw notFound(paymentId);
        }
        return toView(rows);
    }

    /** 소유권을 검사하지 않는 내부 조회. 이미 검사한 결제의 응답을 만드는 서비스만 쓴다. */
    @Transactional(readOnly = true)
    PaymentView view(long paymentId) {
        return toView(rowsOf(paymentId));
    }

    private List<PaymentLegRow> rowsOf(long paymentId) {
        List<PaymentLegRow> rows = payments.findViewRows(paymentId);
        if (rows.isEmpty()) {
            throw notFound(paymentId);
        }
        return rows;
    }

    private static PaymentView toView(List<PaymentLegRow> rows) {
        PaymentLegRow head = rows.getFirst();
        List<LegView> legs = rows.stream()
                .map(row -> new LegView(row.method(), row.legAmount(), row.legStatus()))
                .toList();
        return new PaymentView(head.paymentId(), head.paymentStatus(), head.paymentAmount(), legs,
                head.updatedAt());
    }

    private static PaymentException notFound(long paymentId) {
        return new PaymentException(PaymentErrorCode.PAYMENT_NOT_FOUND, "결제를 찾을 수 없습니다: " + paymentId);
    }
}

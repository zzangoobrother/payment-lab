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

    @Transactional(readOnly = true)
    public PaymentView view(long paymentId) {
        List<PaymentLegRow> rows = payments.findViewRows(paymentId);
        if (rows.isEmpty()) {
            throw new PaymentException(PaymentErrorCode.PAYMENT_NOT_FOUND, "결제를 찾을 수 없습니다: " + paymentId);
        }
        PaymentLegRow head = rows.getFirst();
        List<LegView> legs = rows.stream()
                .map(row -> new LegView(row.method(), row.legAmount(), row.legStatus()))
                .toList();
        return new PaymentView(head.paymentId(), head.paymentStatus(), head.paymentAmount(), legs,
                head.updatedAt());
    }
}

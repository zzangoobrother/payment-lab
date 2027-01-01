package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.CancelStatus;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentCancelItemRepository;
import com.paymentlab.payment.infrastructure.PaymentCancelRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRow;
import com.paymentlab.payment.infrastructure.PaymentQuoteLineRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 결제 조회. Payment와 Leg는 단일 JOIN으로 읽고, 품목과 취소 상태까지 한 읽기 트랜잭션(REPEATABLE_READ)의 같은
 * 스냅샷에서 읽는다.
 */
@Service
public class PaymentQuery {

    private final PaymentRepository payments;
    private final PaymentCancelRepository cancels;

    private final PaymentCancelItemRepository cancelItems;
    private final PaymentQuoteLineRepository quoteLines;

    public PaymentQuery(PaymentRepository payments, PaymentCancelRepository cancels,
            PaymentCancelItemRepository cancelItems, PaymentQuoteLineRepository quoteLines) {
        this.payments = payments;
        this.cancels = cancels;
        this.cancelItems = cancelItems;
        this.quoteLines = quoteLines;
    }

    /** API의 조회. 호출자의 결제가 아니면 없는 결제와 같은 오류를 낸다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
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
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    PaymentView view(long paymentId) {
        return toView(rowsOf(paymentId));
    }

    /**
     * 취소 건으로 응답하기(설계 5.3). 취소 건과 결제를 한 읽기 트랜잭션의 같은 스냅샷에서 읽는다.
     * cancelId가 null이면(취소 건이 없던 때의 키) 결제 상태로 정한다. 본문은 어느 쪽이든 지금의 결제 상태다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    CancelOutcome cancelOutcome(long paymentId, Long cancelId) {
        PaymentView view = toView(rowsOf(paymentId));
        CancelResultKind kind = cancelId == null ? kindOf(view.status()) : kindOf(cancelStatus(cancelId));
        return new CancelOutcome(view, kind);
    }

    private CancelStatus cancelStatus(long cancelId) {
        return cancels.findById(cancelId)
                .orElseThrow(() -> new IllegalStateException("취소 건이 없습니다: cancelId=" + cancelId))
                .status();
    }

    private static CancelResultKind kindOf(CancelStatus status) {
        return switch (status) {
            case IN_PROGRESS -> CancelResultKind.IN_PROGRESS;
            case COMPLETED -> CancelResultKind.CANCELED;
            case REJECTED, NOT_PROCESSED -> CancelResultKind.REJECTED;
        };
    }

    /** PAID는 취소가 이뤄지지 않았다는 뜻이다(이 키의 시도가 거절·미처리로 닫혔다). */
    private static CancelResultKind kindOf(PaymentStatus status) {
        return switch (status) {
            case CANCELED -> CancelResultKind.CANCELED;
            case CANCELING -> CancelResultKind.IN_PROGRESS;
            case PAID -> CancelResultKind.REJECTED;
            default -> throw new IllegalStateException("취소 요청 뒤에 있을 수 없는 결제 상태: " + status);
        };
    }

    private List<PaymentLegRow> rowsOf(long paymentId) {
        List<PaymentLegRow> rows = payments.findViewRows(paymentId);
        if (rows.isEmpty()) {
            throw notFound(paymentId);
        }
        return rows;
    }

    private PaymentView toView(List<PaymentLegRow> rows) {
        PaymentLegRow head = rows.getFirst();
        List<LegView> legs = rows.stream()
                .map(row -> new LegView(row.method(), row.legAmount(), row.legStatus(), row.legCanceledAmount()))
                .toList();
        List<ItemView> items = ItemView.listOf(quoteLines.findByPaymentId(head.paymentId()),
                cancelItems.findCompletedLineIds(head.paymentId()));
        return PaymentView.of(head.paymentId(), head.paymentStatus(), head.paymentAmount(), legs, items,
                head.updatedAt());
    }

    private static PaymentException notFound(long paymentId) {
        return new PaymentException(PaymentErrorCode.PAYMENT_NOT_FOUND, "결제를 찾을 수 없습니다: " + paymentId);
    }
}

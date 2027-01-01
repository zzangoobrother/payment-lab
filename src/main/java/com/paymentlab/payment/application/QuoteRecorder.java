package com.paymentlab.payment.application;

import com.paymentlab.order.OrderItemReader;
import com.paymentlab.order.OrderStub;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentQuote;
import com.paymentlab.payment.domain.PaymentQuoteLine;
import com.paymentlab.payment.domain.QuoteAllocator;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.payment.infrastructure.PaymentQuoteLineRepository;
import com.paymentlab.payment.infrastructure.PaymentQuoteRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/** 결제 TX1 안에서 품목별 금액 확정본을 남긴다(설계 5.2). 주문 행을 잠근 트랜잭션에서 불러야 한다. */
@Component
public class QuoteRecorder {

    private final OrderItemReader orderItems;
    private final PaymentQuoteRepository quotes;
    private final PaymentQuoteLineRepository quoteLines;

    public QuoteRecorder(OrderItemReader orderItems, PaymentQuoteRepository quotes,
            PaymentQuoteLineRepository quoteLines) {
        this.orderItems = orderItems;
        this.quotes = quotes;
        this.quoteLines = quoteLines;
    }

    /**
     * 품목이 없는 주문이면 아무것도 하지 않는다.
     *
     * @param pointAmount POINT Leg 금액. 포인트를 쓰지 않으면 0이다
     * @throws PaymentException 품목의 할인 후 합에서 쿠폰을 뺀 값이 주문 금액과 다르면 AMOUNT_MISMATCH
     */
    public void record(Payment payment, OrderStub order, Money pointAmount, Instant now) {
        List<QuoteItem> items = orderItems.findByOrderId(order.id()).stream()
                .map(item -> new QuoteItem(item.itemRef(), item.listAmount(), item.productDiscount()))
                .toList();
        if (items.isEmpty()) {
            return;
        }
        requireMatchingAmount(items, order);
        PaymentQuote quote = quotes.save(PaymentQuote.of(payment.id(), order.couponDiscount(), now));
        quoteLines.saveAll(QuoteAllocator.allocate(items, order.couponDiscount(), pointAmount).stream()
                .map(line -> PaymentQuoteLine.of(quote.id(), line))
                .toList());
    }

    private static void requireMatchingAmount(List<QuoteItem> items, OrderStub order) {
        Money discounted;
        try {
            discounted = Money.sum(items.stream()
                    .map(item -> item.listAmount().minus(item.productDiscount()))
                    .toList());
        } catch (ArithmeticException e) {
            throw new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, "품목 금액 합계가 표현 범위를 넘습니다");
        }
        // 두 값 모두 0 이상이라 뺄셈은 넘치지 않는다. 쿠폰이 합보다 크면 음수가 되어 주문 금액과 같을 수 없다
        if (discounted.value() - order.couponDiscount().value() != order.amount().value()) {
            throw new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, "품목 금액이 주문 금액과 맞지 않습니다");
        }
    }
}

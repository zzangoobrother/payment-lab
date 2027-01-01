package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.paymentlab.order.OrderStub;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.payment.infrastructure.PaymentQuoteLineRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 결제 TX1이 남기는 품목별 금액 확정본(설계 5.2). */
class QuotePaymentTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;

    @Autowired
    private PaymentQuoteLineRepository quoteLines;

    @Test
    void cardAndPointPaymentStoresQuote() {
        exampleOrder("O-Q1");
        earn(20_000);

        PayOutcome outcome = paymentService.pay(composite("K-1", "O-Q1", 65_000, 20_000, "mock-approve"));

        long paymentId = outcome.view().paymentId();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(lines(paymentId)).containsExactly(
                tuple("A", 60_000L, 6_000L, 3_000L, 12_000L, 39_000L),
                tuple("B", 40_000L, 4_000L, 2_000L, 8_000L, 26_000L));
        assertThat(count("SELECT coupon_discount FROM payment_quote WHERE payment_id = ?", paymentId))
                .isEqualTo(5_000);
        assertThat(quoteLines.findByPaymentId(paymentId).stream().mapToLong(l -> l.cardAmount().value()).sum())
                .isEqualTo(count("SELECT amount FROM payment_leg WHERE method = 'CARD'"));
        assertThat(quoteLines.findByPaymentId(paymentId).stream().mapToLong(l -> l.pointAmount().value()).sum())
                .isEqualTo(count("SELECT amount FROM payment_leg WHERE method = 'POINT'"));
    }

    @Test
    void pointOnlyPaymentStoresQuote() {
        exampleOrder("O-Q2");
        earn(85_000);

        PayOutcome outcome = paymentService.pay(pointOnly("K-1", "O-Q2", 85_000));

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(lines(outcome.view().paymentId())).containsExactly(
                tuple("A", 60_000L, 6_000L, 3_000L, 51_000L, 0L),
                tuple("B", 40_000L, 4_000L, 2_000L, 34_000L, 0L));
    }

    @Test
    void orderWithoutItemsStoresNoQuote() {
        testOrders.create("O-Q3", Channel.ONLINE, AMOUNT);

        PayOutcome outcome = paymentService.pay(command("K-1", "O-Q3", AMOUNT, "mock-approve"));

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(count("SELECT COUNT(*) FROM payment_quote")).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_quote_line")).isZero();
        assertThat(quoteLines.findByPaymentId(outcome.view().paymentId())).isEmpty();
    }

    @Test
    void itemsNotMatchingOrderAmountAreRejected() {
        exampleOrder("O-Q4");
        earn(20_000);
        jdbcTemplate.update("UPDATE orders SET amount = 85001 WHERE order_ref = 'O-Q4'");

        assertThatThrownBy(() -> paymentService.pay(composite("K-1", "O-Q4", 65_001, 20_000, "mock-approve")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));

        for (String table : List.of("payment", "payment_leg", "payment_attempt", "idempotency_request",
                "payment_quote", "payment_quote_line", "point_reservation")) {
            assertThat(count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
        }
    }

    @Test
    void itemRefsDifferingOnlyInCaseAreDistinct() {
        testOrders.createWithItems("O-Q5", Channel.ONLINE, 0, item("a", 2_000, 0), item("A", 1_000, 0));

        PayOutcome outcome = paymentService.pay(command("K-1", "O-Q5", 3_000, "mock-approve"));

        assertThat(lines(outcome.view().paymentId())).containsExactly(
                tuple("A", 1_000L, 0L, 0L, 0L, 1_000L),
                tuple("a", 2_000L, 0L, 0L, 0L, 2_000L));
    }

    @Test
    void repaymentAfterFailureUsesNewPrices() {
        OrderStub order = testOrders.createWithItems("O-Q6", Channel.ONLINE, 0, item("A", 10_000, 0));
        PayOutcome declined = paymentService.pay(command("K-1", "O-Q6", 10_000, "mock-decline"));
        assertThat(declined.view().status()).isEqualTo(PaymentStatus.FAILED);
        jdbcTemplate.update("UPDATE order_item SET list_amount = 12000 WHERE order_id = ?", order.id());
        jdbcTemplate.update("UPDATE orders SET amount = 12000 WHERE id = ?", order.id());

        PayOutcome paid = paymentService.pay(command("K-2", "O-Q6", 12_000, "mock-approve"));

        assertThat(paid.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(lines(paid.view().paymentId()))
                .containsExactly(tuple("A", 12_000L, 0L, 0L, 0L, 12_000L));
        assertThat(lines(declined.view().paymentId()))
                .containsExactly(tuple("A", 10_000L, 0L, 0L, 0L, 10_000L));
        assertThat(count("SELECT COUNT(*) FROM payment_quote")).isEqualTo(2);
    }

    /** 설계 5.2의 예시 주문. 주문 금액은 85,000원이다. */
    private void exampleOrder(String orderRef) {
        testOrders.createWithItems(orderRef, Channel.ONLINE, 5_000, item("A", 60_000, 6_000),
                item("B", 40_000, 4_000));
    }

    private void earn(long amount) {
        testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    /** 정상가, 상품 할인, 쿠폰, 포인트, 카드 순이다. */
    private List<Tuple> lines(long paymentId) {
        List<Tuple> lines = new ArrayList<>();
        quoteLines.findByPaymentId(paymentId).forEach(l -> lines.add(tuple(l.itemRef(), l.listAmount().value(),
                l.productDiscount().value(), l.couponDiscount().value(), l.pointAmount().value(),
                l.cardAmount().value())));
        return lines;
    }

    private static QuoteItem item(String ref, long list, long productDiscount) {
        return new QuoteItem(ref, Money.won(list), Money.won(productDiscount));
    }

    private static PayCommand composite(String key, String orderRef, long card, long point, String token) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(card)),
                        new LegSpec(PaymentMethod.POINT, Money.won(point))), token);
    }

    private static PayCommand pointOnly(String key, String orderRef, long amount) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(amount))), null);
    }
}

package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.order.OrderStub;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** 품목 취소 테스트의 공통 도우미. 품목이 있는 주문을 결제하고 취소 결과를 DB와 결제사에서 읽는다. */
public abstract class PartialCancelScenarios extends RecoveryScenarios {

    protected static final long MEMBER_ID = 1L;

    protected static QuoteItem item(String ref, long listAmount, long productDiscount) {
        return new QuoteItem(ref, Money.won(listAmount), Money.won(productDiscount));
    }

    /**
     * 설계 5.2의 예시. A는 카드 39,000·포인트 12,000, B는 카드 26,000·포인트 8,000이다.
     * 포인트는 20,000을 적립해 모두 쓴다.
     */
    protected long paidExample(String orderRef) {
        return paidItems(orderRef, 5_000, 20_000, item("A", 60_000, 6_000), item("B", 40_000, 4_000));
    }

    /** 품목이 있는 주문을 만들어 끝까지 결제한다. point만큼 적립해 쓰고 나머지는 카드다. */
    protected long paidItems(String orderRef, long coupon, long point, QuoteItem... items) {
        long total = newOrder(orderRef, coupon, items).amount().value();
        List<LegSpec> legs = new ArrayList<>();
        if (total > point) {
            legs.add(new LegSpec(PaymentMethod.CARD, Money.won(total - point)));
        }
        if (point > 0) {
            testPoints.earn(MEMBER_ID, point, testTime.now().plus(Duration.ofDays(30)));
            legs.add(new LegSpec(PaymentMethod.POINT, Money.won(point)));
        }
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef,
                Channel.ONLINE, legs, total > point ? "mock-approve" : null)).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    /** {@link #paidItems}가 결제할 주문을 만든다. 주문 서비스가 등록한 주문이 필요한 테스트가 재정의한다. */
    protected OrderStub newOrder(String orderRef, long coupon, QuoteItem... items) {
        return testOrders.createWithItems(orderRef, Channel.ONLINE, coupon, items);
    }

    /** Leg별 {@code 수단:상태:누적 취소액}. */
    protected List<String> legStates(long paymentId) {
        return jdbcTemplate.queryForList("SELECT CONCAT(method, ':', status, ':', canceled_amount) FROM payment_leg"
                + " WHERE payment_id = ? ORDER BY method", String.class, paymentId);
    }

    /** 취소 건별 {@code 상태:카드 몫:포인트 몫}. */
    protected List<String> cancelStates(long paymentId) {
        return jdbcTemplate.queryForList("SELECT CONCAT(status, ':', card_amount, ':', point_amount)"
                + " FROM payment_cancel WHERE payment_id = ? ORDER BY id", String.class, paymentId);
    }

    /** 완료 표시가 남은 품목. */
    protected List<String> canceledItems(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT l.item_ref FROM payment_cancel_item i
                JOIN payment_quote_line l ON l.id = i.completed_line_id
                JOIN payment_quote q ON q.id = l.quote_id
                WHERE q.payment_id = ? ORDER BY l.item_ref""", String.class, paymentId);
    }

    /** 취소 시도가 결제사에 보낸 금액. */
    protected List<Long> cancelAttemptAmounts(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT a.amount FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL' ORDER BY a.attempt_no""", Long.class, paymentId);
    }

    /** 모의 결제사에 저장된 성공한 취소의 금액(작은 순). */
    protected List<Long> providerCanceledAmounts(long paymentId) {
        try (Connection connection = mockDbConnection("mockpg");
                PreparedStatement statement = connection.prepareStatement("SELECT amount FROM mock_cancellation"
                        + " WHERE original_ext_tx_id = ? AND status = 'CANCELED' ORDER BY amount")) {
            statement.setString(1, authorizationExtTxId(paymentId));
            try (ResultSet rows = statement.executeQuery()) {
                List<Long> amounts = new ArrayList<>();
                while (rows.next()) {
                    amounts.add(rows.getLong(1));
                }
                return amounts;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    protected long pointBalance() {
        return count("SELECT balance FROM point_account WHERE member_id = ?", MEMBER_ID);
    }

    protected long restoreCount() {
        return count("SELECT COUNT(*) FROM point_ledger WHERE action = 'RESTORE'");
    }

    protected long cancelIdempotencyRows() {
        return count("SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'");
    }
}

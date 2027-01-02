package com.orderlab.event;

import com.orderlab.event.PaymentEventRules.Decision;
import com.orderlab.event.PaymentEventRules.OrderState;
import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결제 이벤트를 주문에 한 번만 반영한다(설계 5.7).
 * 주문 행 하나를 잠그고, 주문 변경과 품목 표시와 수신 기록을 한 트랜잭션으로 커밋한다.
 */
@Service
class PaymentEventService {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventService.class);
    private static final String CONSUMER = "ORDER_STATUS";

    private record LockedOrder(long id, OrderState state) {
    }

    /** 로그에 남길 결과와, 거절이면 응답할 오류. */
    private record Result(String name, Problems.Code error) {

        static Result rejected(String reason) {
            return new Result("REJECTED_" + reason, Problems.Code.EVENT_REJECTED);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    PaymentEventService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 새로 반영했거나 같은 이벤트를 이미 반영했으면 정상으로 끝난다.
     *
     * @param sha256 받은 본문 바이트의 해시
     * @throws ProblemException ORDER_NOT_FOUND, SEQUENCE_GAP, EVENT_REJECTED
     */
    void receive(PaymentEvent event, byte[] sha256) {
        String hash = HexFormat.of().formatHex(sha256);
        Result result;
        try {
            result = transaction.execute(status -> apply(event, hash));
        } catch (DuplicateKeyException e) {
            // 다른 주문이 같은 이벤트 ID나 결제 ID를 먼저 썼다. 주문 행 잠금으로는 막지 못한다
            result = Result.rejected("DUPLICATE_KEY");
        }
        log.info("결제 이벤트 수신: eventId={}, paymentId={}, result={}", event.eventId(), event.paymentId(),
                result.name());
        if (result.error() != null) {
            throw new ProblemException(result.error());
        }
    }

    /** 거절하는 길은 모두 쓰기 전에 끝나므로 예외 없이 값으로 돌려도 된다. */
    private Result apply(PaymentEvent event, String hash) {
        Optional<LockedOrder> locked = lock(event.channel(), event.orderRef());
        if (locked.isEmpty()) {
            return new Result("ORDER_NOT_FOUND", Problems.Code.ORDER_NOT_FOUND);
        }
        LockedOrder order = locked.get();
        if (!PaymentEventRules.sameRegistration(order.state(), event)) {
            return Result.rejected(PaymentEventRules.Reason.REGISTRATION.name());
        }
        List<String> received = jdbc.queryForList(
                "SELECT body_sha256 FROM inbox_event WHERE consumer = ? AND order_id = ? AND event_id = ?",
                String.class, CONSUMER, order.id(), event.eventId());
        if (!received.isEmpty()) {
            return received.get(0).equals(hash) ? new Result("DUPLICATE", null) : Result.rejected("BODY");
        }
        return switch (PaymentEventRules.decide(order.state(), event)) {
            case Decision.Apply apply -> {
                save(order.id(), event, apply, hash);
                yield new Result("APPLIED", null);
            }
            case Decision.Gap gap -> new Result("SEQUENCE_GAP", Problems.Code.SEQUENCE_GAP);
            case Decision.Reject reject -> Result.rejected(reject.reason().name());
        };
    }

    private Optional<LockedOrder> lock(String channel, String orderRef) {
        return jdbc.query("""
                SELECT id, registration_id, amount, status, payment_id, canceled_amount, last_sequence
                FROM orders WHERE channel = ? AND order_ref = ? FOR UPDATE
                """, (rs, rowNum) -> {
            long id = rs.getLong("id");
            return new LockedOrder(id, new OrderState(rs.getString("registration_id"), rs.getLong("amount"),
                    rs.getString("status"), rs.getObject("payment_id", Long.class), rs.getLong("canceled_amount"),
                    rs.getLong("last_sequence"), items(id)));
        }, channel, orderRef).stream().findFirst();
    }

    private List<OrderState.Item> items(long orderId) {
        return jdbc.query("SELECT item_ref, canceled_at IS NOT NULL AS canceled FROM order_item WHERE order_id = ?",
                (rs, rowNum) -> new OrderState.Item(rs.getString("item_ref"), rs.getBoolean("canceled")), orderId);
    }

    private void save(long orderId, PaymentEvent event, Decision.Apply apply, String hash) {
        LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO inbox_event (consumer, event_id, order_id, sequence, body_sha256, received_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, CONSUMER, event.eventId(), orderId, event.sequence(), hash, now);
        // 등록의 응답만 유실된 채 결제되면 registered_at이 비어 있다. 결제됐다면 등록된 주문이다
        jdbc.update("""
                UPDATE orders SET status = ?, payment_id = ?, canceled_amount = ?, last_sequence = ?,
                       registered_at = COALESCE(registered_at, ?), updated_at = ?
                WHERE id = ?
                """, apply.newStatus(), event.paymentId(), apply.canceledAmount(), event.sequence(), now, now,
                orderId);
        jdbc.batchUpdate("UPDATE order_item SET canceled_at = ? WHERE order_id = ? AND item_ref = ?",
                apply.itemRefs().stream().map(itemRef -> new Object[] {now, orderId, itemRef}).toList());
    }
}

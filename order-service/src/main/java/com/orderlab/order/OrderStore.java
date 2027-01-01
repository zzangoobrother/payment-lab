package com.orderlab.order;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/** orders와 order_item의 읽기와 쓰기. 트랜잭션은 호출자가 연다. */
@Repository
class OrderStore {

    record StoredOrder(long id, String registrationId, OrderView view) {
    }

    private final JdbcTemplate jdbc;

    OrderStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<StoredOrder> find(Channel channel, String orderRef) {
        return jdbc.query("""
                SELECT id, registration_id, member_id, amount, coupon_discount, status, payment_id, canceled_amount,
                       registered_at IS NOT NULL AS registered
                FROM orders WHERE channel = ? AND order_ref = ?
                """, (rs, rowNum) -> {
            long id = rs.getLong("id");
            return new StoredOrder(id, rs.getString("registration_id"), new OrderView(channel, orderRef,
                    rs.getLong("member_id"), rs.getLong("amount"), rs.getLong("coupon_discount"),
                    rs.getString("status"), rs.getObject("payment_id", Long.class), rs.getLong("canceled_amount"),
                    rs.getBoolean("registered"), items(id)));
        }, channel.name(), orderRef).stream().findFirst();
    }

    /** 주문을 PAYMENT_PENDING, 미등록으로 넣는다. */
    void insert(Channel channel, String orderRef, String registrationId, OrderContent content, Instant now) {
        LocalDateTime createdAt = utc(now);
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO orders (channel, order_ref, registration_id, member_id, amount, coupon_discount,
                                        status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PAYMENT_PENDING', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, channel.name());
            statement.setString(2, orderRef);
            statement.setString(3, registrationId);
            statement.setLong(4, content.memberId());
            statement.setLong(5, content.amount());
            statement.setLong(6, content.couponDiscount());
            statement.setObject(7, createdAt);
            statement.setObject(8, createdAt);
            return statement;
        }, key);
        long orderId = key.getKey().longValue();
        jdbc.batchUpdate("""
                INSERT INTO order_item (order_id, item_ref, list_amount, product_discount) VALUES (?, ?, ?, ?)
                """, content.items().stream()
                .map(item -> new Object[] {orderId, item.itemRef(), item.listAmount(), item.productDiscount()})
                .toList());
    }

    /**
     * 등록 완료를 표시한다. 결제 이벤트가 등록 응답보다 먼저 반영될 수 있으므로 이 한 열만, 비어 있을 때만 채운다.
     */
    void markRegistered(long orderId, Instant now) {
        jdbc.update("UPDATE orders SET registered_at = ? WHERE id = ? AND registered_at IS NULL",
                utc(now), orderId);
    }

    private List<OrderView.Item> items(long orderId) {
        return jdbc.query("""
                SELECT item_ref, list_amount, product_discount, canceled_at IS NOT NULL AS canceled
                FROM order_item WHERE order_id = ? ORDER BY id
                """, (rs, rowNum) -> new OrderView.Item(rs.getString("item_ref"), rs.getLong("list_amount"),
                rs.getLong("product_discount"), rs.getBoolean("canceled")), orderId);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

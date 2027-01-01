package com.paymentlab.order;

import com.paymentlab.shared.money.Money;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 주문 품목을 잠금 없이 읽기만 한다. 품목이 없는 주문은 빈 목록이다. */
@Repository
public class OrderItemReader {

    /** 주문의 품목 한 줄. */
    public record OrderItem(String itemRef, Money listAmount, Money productDiscount) {
    }

    private final JdbcTemplate jdbcTemplate;

    public OrderItemReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<OrderItem> findByOrderId(long orderId) {
        return jdbcTemplate.query(
                "SELECT item_ref, list_amount, product_discount FROM order_item WHERE order_id = ?",
                (rs, rowNum) -> new OrderItem(rs.getString("item_ref"), Money.won(rs.getLong("list_amount")),
                        Money.won(rs.getLong("product_discount"))),
                orderId);
    }
}

package com.orderlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orderlab.support.OrderIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessException;

class SchemaTest extends OrderIntegrationTest {

    private void insert(String status, Long paymentId, long canceledAmount, long lastSequence) {
        jdbc.update("""
                INSERT INTO orders (channel, order_ref, registration_id, member_id, amount, coupon_discount, status,
                                    payment_id, canceled_amount, last_sequence, created_at, updated_at)
                VALUES ('ONLINE', 'O-1', 'r-1', 1, 100, 0, ?, ?, ?, ?, NOW(6), NOW(6))
                """, status, paymentId, canceledAmount, lastSequence);
    }

    @ParameterizedTest
    @CsvSource({"PAYMENT_PENDING,,0,0", "PAID,10,0,1", "PARTIALLY_CANCELED,10,1,2", "CANCELED,10,100,2"})
    void acceptsRowsOfStatusTable(String status, Long paymentId, long canceled, long sequence) {
        insert(status, paymentId, canceled, sequence);

        assertThat(countOrders()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({
            "PAYMENT_PENDING,10,0,0", "PAYMENT_PENDING,,1,0", "PAYMENT_PENDING,,0,1",
            "PAID,,0,1", "PAID,10,1,1",
            "PARTIALLY_CANCELED,10,0,2", "PARTIALLY_CANCELED,10,100,2",
            "CANCELED,10,99,2",
            "PARTIALLY_CANCELED,,1,2", "CANCELED,,100,2",
            "UNKNOWN,10,0,0"})
    void rejectsRowsAgainstStatusTable(String status, Long paymentId, long canceled, long sequence) {
        assertThatThrownBy(() -> insert(status, paymentId, canceled, sequence))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_orders_status");
    }

    @Test
    void hasNamedUniqueKeys() {
        assertThat(jdbc.queryForList("""
                SELECT CONCAT(table_name, '.', index_name, '(', GROUP_CONCAT(column_name ORDER BY seq_in_index), ')')
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND non_unique = 0 AND index_name LIKE 'uk%'
                GROUP BY table_name, index_name
                """, String.class)).containsExactlyInAnyOrder(
                "orders.uk_orders_channel_ref(channel,order_ref)",
                "orders.uk_orders_registration(registration_id)",
                "orders.uk_orders_payment(payment_id)",
                "order_item.uk_order_item_ref(order_id,item_ref)",
                "inbox_event.uk_inbox_event_id(consumer,event_id)",
                "inbox_event.uk_inbox_event_sequence(consumer,order_id,sequence)");
    }
}

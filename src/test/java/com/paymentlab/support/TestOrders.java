package com.paymentlab.support;

import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;

/** 테스트용 주문 생성 도우미. memberId는 1로 고정한다. */
@TestComponent
public class TestOrders {

    private static final long MEMBER_ID = 1L;

    private final OrderStubRepository orders;

    @Autowired
    public TestOrders(OrderStubRepository orders) {
        this.orders = orders;
    }

    /** 테스트 편의를 위해 long 금액을 받아 Money로 감싼 뒤 저장한다. */
    public OrderStub create(String orderRef, Channel channel, long amount) {
        return orders.save(OrderStub.of(orderRef, channel, MEMBER_ID, Money.won(amount), Instant.now()));
    }
}

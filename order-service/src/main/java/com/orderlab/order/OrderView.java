package com.orderlab.order;

import java.util.List;

/** 주문 조회와 생성의 응답. 품목은 저장 순서다. */
public record OrderView(Channel channel, String orderRef, long memberId, long amount, long couponDiscount,
        String status, Long paymentId, long canceledAmount, boolean registered, List<Item> items) {

    public record Item(String itemRef, long listAmount, long productDiscount, boolean canceled) {
    }

    /** 등록할 때의 내용. */
    OrderContent content() {
        return new OrderContent(memberId, amount, couponDiscount, items.stream()
                .map(item -> new OrderContent.Item(item.itemRef(), item.listAmount(), item.productDiscount()))
                .toList());
    }
}

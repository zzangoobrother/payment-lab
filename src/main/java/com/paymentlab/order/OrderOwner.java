package com.paymentlab.order;

import com.paymentlab.shared.Channel;

/** 소유권 판정에 쓰는 주문의 ID·채널·회원. 주문 엔티티를 올리지 않고 잠금 없이 읽는다. */
public record OrderOwner(long orderId, Channel channel, long memberId) {
}

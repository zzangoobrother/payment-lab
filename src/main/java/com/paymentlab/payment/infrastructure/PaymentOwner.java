package com.paymentlab.payment.infrastructure;

import com.paymentlab.shared.Channel;

/** 소유권 판정에 쓰는 결제의 채널·회원. 결제 엔티티를 올리지 않고 읽는다. */
public record PaymentOwner(Channel channel, long memberId) {
}

package com.paymentlab.payment.application;

import java.util.Objects;

/** 카드 전액 취소 요청. 본문이 없으므로 호출자, 멱등 키, 대상 결제 ID만 담는다. */
public record CancelCommand(Caller caller, String idempotencyKey, long paymentId) {

    public CancelCommand {
        Objects.requireNonNull(caller, "caller");
    }
}

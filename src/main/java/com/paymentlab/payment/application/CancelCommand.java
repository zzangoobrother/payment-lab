package com.paymentlab.payment.application;

import java.util.List;
import java.util.Objects;

/** 취소 요청. itemRefs가 null이면 남은 것 전부를 취소한다. */
public record CancelCommand(Caller caller, String idempotencyKey, long paymentId, List<String> itemRefs) {

    public CancelCommand {
        Objects.requireNonNull(caller, "caller");
        if (itemRefs != null) {
            itemRefs = List.copyOf(itemRefs);
            // 빈 목록이 전체 취소로 읽히면 안 된다
            if (itemRefs.isEmpty()) {
                throw new IllegalArgumentException("itemRefs는 비어 있을 수 없습니다");
            }
        }
    }

    /** 남은 것 전부의 취소. */
    public CancelCommand(Caller caller, String idempotencyKey, long paymentId) {
        this(caller, idempotencyKey, paymentId, null);
    }
}

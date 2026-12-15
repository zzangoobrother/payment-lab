package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.shared.Channel;
import java.util.List;

/** 결제 요청. authToken은 저장·로그 대상이 아니므로 toString에서 가린다. */
public record PayCommand(String idempotencyKey, String orderRef, Channel channel, List<LegSpec> legs,
        String authToken) {

    @Override
    public String toString() {
        return "PayCommand[idempotencyKey=" + idempotencyKey
                + ", orderRef=" + orderRef
                + ", channel=" + channel
                + ", legs=" + legs
                + ", authToken=****]";
    }
}

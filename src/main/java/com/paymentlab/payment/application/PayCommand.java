package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.shared.Channel;
import java.util.List;

/**
 * 결제 요청. authToken은 저장·로그 대상이 아니므로 toString에서 가린다.
 * cardGroup이 null이면 {@link #DEFAULT_CARD_GROUP}으로 본다.
 */
public record PayCommand(String idempotencyKey, String orderRef, Channel channel, List<LegSpec> legs,
        String authToken, String cardGroup) {

    /** 카드 유형을 밝히지 않은 요청의 카드 유형. */
    public static final String DEFAULT_CARD_GROUP = "GENERAL";

    public PayCommand {
        cardGroup = cardGroup == null ? DEFAULT_CARD_GROUP : cardGroup;
    }

    /** 카드 유형 없이 만든다(GENERAL). */
    public PayCommand(String idempotencyKey, String orderRef, Channel channel, List<LegSpec> legs,
            String authToken) {
        this(idempotencyKey, orderRef, channel, legs, authToken, null);
    }

    @Override
    public String toString() {
        return "PayCommand[idempotencyKey=" + idempotencyKey
                + ", orderRef=" + orderRef
                + ", channel=" + channel
                + ", legs=" + legs
                + ", cardGroup=" + cardGroup
                + ", authToken=****]";
    }
}

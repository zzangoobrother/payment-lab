package com.paymentlab.payment.api;

import com.paymentlab.shared.Channel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;

/** 결제 생성 요청 본문. authToken은 toString에서 가린다. */
public record PaymentRequest(
        @NotBlank String orderRef,
        @NotNull Channel channel,
        @NotEmpty List<@NotNull @Valid LegRequest> legs,
        @NotBlank String authToken) {

    @Override
    public String toString() {
        return "PaymentRequest[orderRef=" + orderRef + ", channel=" + channel + ", legs=" + legs
                + ", authToken=****]";
    }
}

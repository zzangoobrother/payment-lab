package com.paymentlab.payment.api;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.CardGroups;
import com.paymentlab.shared.Channel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/** 결제 생성 요청 본문. authToken은 toString에서 가린다. */
public record PaymentRequest(
        // orders.order_ref VARCHAR(64)과 맞춘다
        @NotBlank @Size(max = 64) String orderRef,
        @NotNull Channel channel,
        @NotEmpty List<@NotNull @Valid LegRequest> legs,
        // CARD Leg가 있을 때만 필수다(아래 검증과 TX1에서 검사). 포인트 단독이면 생략할 수 있고 보내도 무시한다.
        // Mock Gateway는 토큰 길이를 제한하지 않아 임의 상한 512자를 둔다
        @Size(max = 512) String authToken,
        // 선택. 생략하면 GENERAL로 본다. 빈 문자열·소문자·'*'는 거부한다
        @Pattern(regexp = CardGroups.REGEX) String cardGroup) {

    /**
     * CARD Leg가 있으면 authToken이 필수다. 본문 검증 단계에서 막아, 토큰 누락이 Idempotency-Key 검사보다 먼저
     * 400 INVALID_REQUEST가 되게 한다. legs 자체의 누락·null 원소는 필드 제약이 따로 거부한다.
     */
    @JsonIgnore
    @AssertTrue
    public boolean isAuthTokenPresentForCard() {
        boolean hasCard = legs != null && legs.stream()
                .anyMatch(leg -> leg != null && leg.method() == PaymentMethod.CARD);
        return !hasCard || (authToken != null && !authToken.isBlank());
    }

    @Override
    public String toString() {
        return "PaymentRequest[orderRef=" + orderRef + ", channel=" + channel + ", legs=" + legs
                + ", cardGroup=" + cardGroup + ", authToken=****]";
    }
}

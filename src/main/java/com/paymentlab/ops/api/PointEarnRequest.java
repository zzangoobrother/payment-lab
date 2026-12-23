package com.paymentlab.ops.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** 적립 요청 본문. expiresAt은 ISO-8601 문자열로 받아 컨트롤러가 해석한다. */
public record PointEarnRequest(
        @NotNull @Positive Long memberId,
        @NotNull @Positive Long amount,
        @NotNull String expiresAt,
        // point_lot.earn_ref VARCHAR(64)과 맞춘다
        @NotBlank @Size(max = 64) String earnRef) {
}

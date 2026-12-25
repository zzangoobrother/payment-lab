package com.paymentlab.ops.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 수수료 정책 버전 하나(설계 5.9).
 *
 * @param seq          등록 순서
 * @param reconciledAt 대사에 반영한 시각. 아직이면 null
 */
public record FeePolicyView(String version, LocalDate effectiveFrom, long seq, List<Rate> rates, String registeredBy,
        String reason, Instant registeredAt, Instant reconciledAt) {

    /** 결제사별 요율. 등록 요청도 같은 형태로 받는다. */
    public record Rate(String provider, BigDecimal feeRate) {
    }

    public record Listing(List<FeePolicyView> items) {
    }
}

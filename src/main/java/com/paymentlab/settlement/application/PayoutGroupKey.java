package com.paymentlab.settlement.application;

/** 지급 그룹의 식별자(설계 5.7). */
public record PayoutGroupKey(String provider, String payoutGroupId) {
}

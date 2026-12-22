package com.paymentlab.point.application;

import com.paymentlab.shared.money.Money;
import java.time.Instant;

/** 적립 결과. replayed=true는 같은 earnRef의 기존 적립을 그대로 돌려준 것이다. */
public record EarnResult(long lotId, long memberId, Money amount, Instant expiresAt, boolean replayed) {
}

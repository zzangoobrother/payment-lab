package com.paymentlab.point.application;

import com.paymentlab.shared.money.Money;
import java.time.Instant;

/** 포인트 적립 요청. earnRef가 재생 판정의 키다. */
public record EarnCommand(long memberId, Money amount, Instant expiresAt, String earnRef) {
}

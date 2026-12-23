package com.paymentlab.point.application;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;

/**
 * 회원의 포인트 잔액. available = balance - reserved이고, spendable은 유효 Lot의 (remaining - reserved) 합이다.
 * 만료 처리 전의 만료 Lot 잔액은 available에는 남고 spendable에서는 빠진다.
 */
public record PointBalanceView(long memberId, Money balance, Money reserved, Money available, Money spendable,
        List<LotView> lots) {

    public record LotView(long lotId, String earnRef, Money earnedAmount, Money remaining, Money reserved,
            Instant expiresAt) {
    }
}

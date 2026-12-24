package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;
import java.time.Instant;

/**
 * 청구 대상인 카드 원장 한 줄. 결제 테이블에서 읽은 값이다.
 *
 * @param action              AUTHORIZE 또는 CANCEL
 * @param provider            원장의 시도가 간 결제사
 * @param extTxId             원장 시도의 외부 거래 ID
 * @param authorizationExtTxId 같은 Leg의 승인 원장 시도의 외부 거래 ID. 승인 원장은 자기 값이다
 * @param createdAt           원장 생성 시각
 * @param attemptCreatedAt    원장 시도의 생성 시각
 */
public record CardEntry(long entryId, long legId, long paymentId, String action, Money amount, String provider,
        String extTxId, String authorizationExtTxId, Instant createdAt, Instant attemptCreatedAt) {
}

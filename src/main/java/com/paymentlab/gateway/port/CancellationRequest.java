package com.paymentlab.gateway.port;

import com.paymentlab.shared.money.Money;
import java.time.Instant;

/**
 * 결제사 취소 요청. merchantRequestId는 취소 시도의 요청 ID이며 전송 시 cancelRequestId로 나간다.
 */
public record CancellationRequest(String provider, String merchantRequestId, String originalExtTxId, Money amount,
        Instant requestedAt) {}

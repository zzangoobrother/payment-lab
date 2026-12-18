package com.paymentlab.gateway.port;

import com.paymentlab.shared.money.Money;
import java.time.Instant;

/**
 * 결제사 승인 요청. requestedAt은 Attempt 생성 시각으로, 결제사가 유효 기한을 판단하는 기준이다. authToken은 저장·로그 대상이 아니므로 toString에서 가린다.
 */
public record AuthorizationRequest(String provider, String merchantRequestId, Money amount, String authToken,
        Instant requestedAt) {

    @Override
    public String toString() {
        return "AuthorizationRequest[provider=" + provider
                + ", merchantRequestId=" + merchantRequestId
                + ", amount=" + amount
                + ", authToken=****"
                + ", requestedAt=" + requestedAt + "]";
    }
}

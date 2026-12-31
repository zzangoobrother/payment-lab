package com.paymentlab.gateway.port;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.Objects;

/**
 * 결제사 승인 요청. requestedAt은 Attempt 생성 시각으로, 결제사가 유효 기한을 판단하는 기준이다. authToken은 저장·로그 대상이 아니므로 toString에서 가린다.
 * channel은 앱 안에서 동시 승인 한도를 나눠 쓰는 데만 쓰고 결제사에는 보내지 않는다.
 */
public record AuthorizationRequest(String provider, String merchantRequestId, Money amount, String authToken,
        Instant requestedAt, Channel channel) {

    public AuthorizationRequest {
        Objects.requireNonNull(channel, "channel");
    }

    @Override
    public String toString() {
        return "AuthorizationRequest[provider=" + provider
                + ", merchantRequestId=" + merchantRequestId
                + ", amount=" + amount
                + ", authToken=****"
                + ", requestedAt=" + requestedAt
                + ", channel=" + channel + "]";
    }
}

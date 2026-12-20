package com.paymentlab.ops.application;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 운영 API 설정(payment.ops.*).
 *
 * @param token 운영 API 인증 토큰. 비어 있으면 운영 API 전체가 401이다(설정 누락 시 열리지 않는다)
 */
@ConfigurationProperties("payment.ops")
public record OpsProperties(@DefaultValue("") String token) {

    /** record 기본 toString이 토큰을 노출하지 않도록 가린다. */
    @Override
    public String toString() {
        return "OpsProperties[token=****]";
    }
}

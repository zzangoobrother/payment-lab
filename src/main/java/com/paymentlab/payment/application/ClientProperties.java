package com.paymentlab.payment.application;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 결제 API의 채널별 비밀값 설정(payment.client.*).
 *
 * @param onlineToken ONLINE 앞단의 비밀값. 비어 있거나 공백뿐이면 ONLINE 요청은 전부 401이다
 * @param posToken    POS 앞단의 비밀값. 비어 있거나 공백뿐이면 POS 요청은 전부 401이다
 */
@ConfigurationProperties("payment.client")
public record ClientProperties(@DefaultValue("") String onlineToken, @DefaultValue("") String posToken) {

    public ClientProperties {
        // 두 값이 같으면 호출자의 종류를 정할 수 없으므로 기동에 실패시킨다. 예외 문구에 값을 넣지 않는다
        if (onlineToken != null && !onlineToken.isBlank() && onlineToken.equals(posToken)) {
            throw new IllegalArgumentException(
                    "payment.client.online-token과 payment.client.pos-token은 서로 달라야 합니다");
        }
    }

    /** record 기본 toString이 비밀값을 노출하지 않도록 가린다. */
    @Override
    public String toString() {
        return "ClientProperties[onlineToken=****, posToken=****]";
    }
}

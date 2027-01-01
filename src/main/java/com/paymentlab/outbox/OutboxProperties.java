package com.paymentlab.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 주문 서비스 전송 설정(payment.outbox.*).
 *
 * @param orderServiceUrl   주문 서비스 주소. 비어 있으면 보내지 않는다. 끝의 {@code /}는 뗀다
 * @param orderServiceToken 이벤트 수신 API의 비밀값(X-Service-Token). 주소가 있는데 비면 기동에 실패한다
 */
@ConfigurationProperties("payment.outbox")
public record OutboxProperties(@DefaultValue("") String orderServiceUrl,
        @DefaultValue("") String orderServiceToken,
        @DefaultValue("300ms") Duration connectTimeout,
        @DefaultValue("2s") Duration readTimeout) {

    public OutboxProperties {
        orderServiceUrl = orderServiceUrl == null || orderServiceUrl.isBlank() ? ""
                : orderServiceUrl.strip().replaceAll("/+$", "");
        // 예외 문구에 설정값을 넣지 않는다
        if (!orderServiceUrl.isEmpty() && (orderServiceToken == null || orderServiceToken.isBlank())) {
            throw new IllegalArgumentException(
                    "payment.outbox.order-service-url이 있으면 payment.outbox.order-service-token이 필요합니다");
        }
    }

    public boolean enabled() {
        return !orderServiceUrl.isEmpty();
    }

    /** record 기본 toString이 비밀값을 노출하지 않도록 가린다. */
    @Override
    public String toString() {
        return "OutboxProperties[orderServiceUrl=" + orderServiceUrl + ", orderServiceToken=****, connectTimeout="
                + connectTimeout + ", readTimeout=" + readTimeout + "]";
    }
}

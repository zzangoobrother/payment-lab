package com.paymentlab.outbox.worker;

import com.paymentlab.outbox.OutboxProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 기동 시 주문 등록은 받는데 전송 주소가 비어 있으면 WARN을 남긴다(기동 실패 아님).
 * 이 상태에서는 이벤트가 저장되기만 하고 나가지 않는데, 전송을 켜지 않으면 적체 지표와 알림도 없다.
 */
@Component
public class OutboxDeliveryCheck {

    private static final Logger log = LoggerFactory.getLogger(OutboxDeliveryCheck.class);

    private final OutboxProperties properties;
    private final String registrationToken;

    public OutboxDeliveryCheck(OutboxProperties properties,
            @Value("${payment.order.registration-token:}") String registrationToken) {
        this.properties = properties;
        this.registrationToken = registrationToken;
    }

    @PostConstruct
    void warnIfEventsStayHere() {
        if (!registrationToken.isBlank() && !properties.enabled()) {
            log.warn("주문 등록은 받지만 payment.outbox.order-service-url이 비어 있어 결제 이벤트를 보내지 않습니다");
        }
    }
}

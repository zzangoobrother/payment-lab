package com.paymentlab.outbox.worker;

import com.paymentlab.outbox.OutboxProperties;
import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 전송 설정. 주문 서비스 주소가 있을 때만 OutboxSender를 등록하고, 배경 스레드(OutboxScheduler)는
 * payment.outbox.sender-enabled가 true(기본)일 때만 더한다. 이벤트 저장은 이 설정과 무관하다.
 */
@Configuration
@Conditional(OutboxConfig.OrderServiceConfigured.class)
public class OutboxConfig {

    /**
     * {@link OutboxProperties#enabled()}와 같은 판단이다. application.yml이 주소에 빈 기본값을 두므로 속성이 있는지만
     * 보는 조건은 쓸 수 없다. 적체 지표(ops의 OutboxSnapshot)도 이 조건을 쓴다.
     */
    public static class OrderServiceConfigured implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !context.getEnvironment().getProperty("payment.outbox.order-service-url", "").isBlank();
        }
    }

    @Bean
    OutboxSender outboxSender(OutboxStore store, OrderEventClient client, OutboxProperties properties, Clock clock,
            MeterRegistry registry) {
        return new OutboxSender(store, client, properties, clock, registry);
    }

    @Bean
    @ConditionalOnProperty(name = "payment.outbox.sender-enabled", havingValue = "true", matchIfMissing = true)
    OutboxScheduler outboxScheduler(OutboxSender sender, OutboxProperties properties) {
        return new OutboxScheduler(sender, properties);
    }
}

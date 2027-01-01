package com.paymentlab.outbox;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 주문 서비스 전송 설정(payment.outbox.*, Phase 6c 설계 5.6).
 *
 * @param orderServiceUrl   주문 서비스 주소. 비어 있으면 보내지 않는다. 끝의 {@code /}는 뗀다. http나 https 주소가
 *                          아니면 기동에 실패한다
 * @param orderServiceToken 이벤트 수신 API의 비밀값(X-Service-Token). 주소가 있는데 비면 기동에 실패한다
 * @param senders           전송 스레드 수. 1~8
 * @param batchSize         한 번에 선점하는 이벤트 수. 1~10
 * @param pollInterval      보낼 것이 없을 때 쉬는 시간
 * @param lease             선점 기한. batchSize × (연결 + 읽기 제한)보다 길어야 한다
 * @param pauseOnFailure    응답이 없거나 실행이 실패했을 때 그 스레드가 쉬는 시간
 * @param senderEnabled     배경 전송 스레드를 돌릴지. 테스트가 끄고 한 바퀴씩 직접 부른다
 */
@ConfigurationProperties("payment.outbox")
public record OutboxProperties(@DefaultValue("") String orderServiceUrl,
        @DefaultValue("") String orderServiceToken,
        @DefaultValue("300ms") Duration connectTimeout,
        @DefaultValue("2s") Duration readTimeout,
        @DefaultValue("4") int senders,
        @DefaultValue("10") int batchSize,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("30s") Duration lease,
        @DefaultValue("5s") Duration pauseOnFailure,
        @DefaultValue("true") boolean senderEnabled) {

    public OutboxProperties {
        if (orderServiceUrl == null || orderServiceUrl.isBlank()) {
            orderServiceUrl = "";
        } else {
            orderServiceUrl = requireHttpUrl(orderServiceUrl.strip().replaceAll("/+$", ""));
        }
        // 예외 문구에 설정값을 넣지 않는다
        if (!orderServiceUrl.isEmpty() && (orderServiceToken == null || orderServiceToken.isBlank())) {
            throw new IllegalArgumentException(
                    "payment.outbox.order-service-url이 있으면 payment.outbox.order-service-token이 필요합니다");
        }
        requirePositive(connectTimeout, "connect-timeout");
        requirePositive(readTimeout, "read-timeout");
        requirePositive(pollInterval, "poll-interval");
        requirePositive(pauseOnFailure, "pause-on-failure");
        if (senders < 1 || senders > 8) {
            throw new IllegalArgumentException("payment.outbox.senders는 1~8이어야 합니다");
        }
        if (batchSize < 1 || batchSize > 10) {
            throw new IllegalArgumentException("payment.outbox.batch-size는 1~10이어야 합니다");
        }
        // 묶음을 다 보내기 전에 선점이 만료되면 다른 작업자가 같은 이벤트를 또 보낸다
        if (lease == null || lease.compareTo(connectTimeout.plus(readTimeout).multipliedBy(batchSize)) <= 0) {
            throw new IllegalArgumentException(
                    "payment.outbox.lease는 batch-size × (connect-timeout + read-timeout)보다 길어야 합니다");
        }
    }

    /** 설정값은 비밀을 담을 수 있어 예외의 메시지와 원인에 넣지 않는다. */
    private static String requireHttpUrl(String url) {
        try {
            URI uri = URI.create(url);
            // 사용자 정보는 toString과 로그에 남고, 쿼리가 있으면 뒤에 붙는 경로가 쿼리로 들어간다
            if (uri.getHost() != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return url;
            }
        } catch (IllegalArgumentException e) {
            // 아래에서 값 없이 던진다
        }
        throw new IllegalArgumentException("payment.outbox.order-service-url은 사용자 정보와 쿼리가 없는 http 또는 https 주소여야 합니다");
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || !value.isPositive()) {
            throw new IllegalArgumentException("payment.outbox." + name + "은(는) 0보다 커야 합니다");
        }
    }

    public boolean enabled() {
        return !orderServiceUrl.isEmpty();
    }

    /** record 기본 toString이 비밀값을 노출하지 않도록 가린다. */
    @Override
    public String toString() {
        return "OutboxProperties[orderServiceUrl=" + orderServiceUrl + ", orderServiceToken=****, connectTimeout="
                + connectTimeout + ", readTimeout=" + readTimeout + ", senders=" + senders + ", batchSize=" + batchSize
                + ", pollInterval=" + pollInterval + ", lease=" + lease + ", pauseOnFailure=" + pauseOnFailure
                + ", senderEnabled=" + senderEnabled + "]";
    }
}

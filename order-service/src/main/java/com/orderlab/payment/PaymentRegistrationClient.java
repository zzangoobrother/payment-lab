package com.orderlab.payment;

import com.orderlab.order.Channel;
import com.orderlab.order.OrderContent;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 결제의 주문 등록 API를 부른다. 로그에는 결과만 남기고 본문과 비밀값은 남기지 않는다. */
@Component
public class PaymentRegistrationClient {

    public enum Outcome {
        /** 결제에 등록됐다 */
        REGISTERED,
        /** 결제가 거절했다. 다시 보내도 같다 */
        REJECTED,
        /** 등록됐는지 모른다. 다시 보내야 한다 */
        UNKNOWN
    }

    private record Registration(long memberId, long amount, long couponDiscount, List<OrderContent.Item> items,
            String registrationId) {
    }

    private static final Logger log = LoggerFactory.getLogger(PaymentRegistrationClient.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(300);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);

    private final RestClient client;
    private final String token;

    PaymentRegistrationClient(@Value("${payment.base-url}") String baseUrl,
            @Value("${payment.order-registration-token}") String token) {
        URI uri = parseBaseUrl(baseUrl);
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.client = RestClient.builder().baseUrl(uri.toString()).requestFactory(requestFactory).build();
        this.token = token;
    }

    /** 설정값은 비밀을 담을 수 있어 예외의 메시지와 원인에 넣지 않는다. */
    private static URI parseBaseUrl(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.replaceAll("/+$", ""));
            if (uri.getHost() != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException e) {
            // 아래에서 값 없이 던진다
        }
        throw new IllegalStateException("payment.base-url은 사용자 정보와 쿼리가 없는 http 또는 https 주소여야 합니다");
    }

    public Outcome register(Channel channel, String orderRef, OrderContent content, String registrationId) {
        int status;
        try {
            status = client.put()
                    .uri("/v1/internal/orders/{channel}/{orderRef}", channel.name(), orderRef)
                    .header("X-Service-Token", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Registration(content.memberId(), content.amount(), content.couponDiscount(),
                            content.items(), registrationId))
                    .exchange((request, response) -> response.getStatusCode().value());
        } catch (RuntimeException e) {
            // 예외 메시지에는 헤더 값이 섞일 수 있어 종류만 남긴다
            log.warn("주문 등록 호출 실패: {}", e.getClass().getSimpleName());
            return Outcome.UNKNOWN;
        }
        if (status == 200 || status == 201) {
            return Outcome.REGISTERED;
        }
        log.warn("주문 등록 응답: {}", status);
        return status == 400 || status == 409 || status == 422 ? Outcome.REJECTED : Outcome.UNKNOWN;
    }
}

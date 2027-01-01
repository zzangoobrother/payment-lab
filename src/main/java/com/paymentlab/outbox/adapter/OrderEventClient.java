package com.paymentlab.outbox.adapter;

import com.paymentlab.outbox.OutboxProperties;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 주문 서비스의 이벤트 수신 API 호출(설계 5.6). 한 번 보내고 응답을 분류한다. 예외를 던지지 않으며 리다이렉트는
 * 따르지 않는다. 결과에는 상태 코드나 실패 종류만 담고 응답 본문은 읽지 않는다.
 */
@Component
@EnableConfigurationProperties(OutboxProperties.class)
public class OrderEventClient {

    public enum Kind {
        /** 받는 쪽이 반영했다(2xx). */
        ACCEPTED,
        /** 다시 보내도 같은 결과다(400, 404, 409, 422). */
        REJECTED,
        /** 그 밖의 응답이거나 응답이 없다. */
        UNAVAILABLE
    }

    /** @param detail {@code HTTP_422}, {@code TIMEOUT}처럼 32자 이하 */
    public record SendResult(Kind kind, String detail) {
    }

    /** 순환 원인 체인에서 무한 루프에 빠지지 않도록 하는 탐색 깊이 상한. */
    private static final int MAX_CAUSE_DEPTH = 20;

    private final OutboxProperties properties;
    private final RestClient client;

    public OrderEventClient(OutboxProperties properties) {
        this.properties = properties;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        this.client = RestClient.builder().requestFactory(requestFactory).build();
    }

    public SendResult send(String payload) {
        try {
            return client.post()
                    .uri(URI.create(properties.orderServiceUrl() + "/v1/payment-events"))
                    .header("X-Service-Token", properties.orderServiceToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.getBytes(StandardCharsets.UTF_8))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        // 본문은 쓰지 않는다. 먼저 닫아 남은 본문을 비우며 기다리지 않게 한다
                        try {
                            response.getBody().close();
                        } catch (IOException ignored) {
                            // 상태 코드를 이미 받았으므로 결과를 바꾸지 않는다
                        }
                        return classify(status);
                    });
        } catch (RuntimeException e) {
            return new SendResult(Kind.UNAVAILABLE, failureOf(e));
        }
    }

    private static SendResult classify(int status) {
        Kind kind = switch (status) {
            case 400, 404, 409, 422 -> Kind.REJECTED;
            default -> status >= 200 && status < 300 ? Kind.ACCEPTED : Kind.UNAVAILABLE;
        };
        return new SendResult(kind, "HTTP_" + status);
    }

    /** HttpConnectTimeoutException은 HttpTimeoutException의 하위 타입이므로 먼저 검사한다. */
    private static String failureOf(Throwable failure) {
        Throwable t = failure;
        boolean io = false;
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++, t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException || t instanceof ConnectException
                    || t instanceof UnknownHostException) {
                return "CONNECT_FAILED";
            }
            if (t instanceof HttpTimeoutException) {
                return "TIMEOUT";
            }
            io |= t instanceof IOException;
        }
        return io ? "IO_ERROR" : "CLIENT_ERROR";
    }
}

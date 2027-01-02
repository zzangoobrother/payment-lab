package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.outbox.adapter.OrderEventClient.Kind;
import com.paymentlab.outbox.adapter.OrderEventClient.SendResult;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.FakeOrderService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/** 주문 서비스로 보내는 HTTP 호출과 응답 분류(Phase 6c 설계 5.6), 전송 설정. */
class OrderEventClientTest {

    private static final String TOKEN = "test-event-token";
    private static final String PAYLOAD = "{\"orderRef\":\"가\\\"😀\"}";

    private final FakeOrderService orderService = new FakeOrderService();

    @Configuration
    @EnableConfigurationProperties(OutboxProperties.class)
    static class PropertiesOnly {
    }

    @AfterEach
    void stop() {
        orderService.close();
    }

    private static OrderEventClient client(String url) {
        return new OrderEventClient(properties(url, Duration.ofMillis(500)));
    }

    private static OutboxProperties properties(String url, Duration readTimeout) {
        return new OutboxProperties(url, TOKEN, Duration.ofMillis(300), readTimeout, 4, 10, Duration.ofMillis(500),
                Duration.ofSeconds(30), Duration.ofSeconds(5), true);
    }

    @ParameterizedTest
    @CsvSource({"200, ACCEPTED", "302, UNAVAILABLE", "400, REJECTED", "401, UNAVAILABLE", "404, REJECTED",
            "409, REJECTED", "422, REJECTED", "500, UNAVAILABLE"})
    void classifiesByStatus(int status, Kind kind) {
        orderService.respondWith(status);

        SendResult result = client(orderService.url()).send(PAYLOAD);

        assertThat(result).isEqualTo(new SendResult(kind, "HTTP_" + status));
        // 리다이렉트를 따라가면 요청이 둘이 된다
        assertThat(orderService.received()).hasSize(1);
    }

    @Test
    void sendsTokenPathAndUtf8Body() {
        client(orderService.url()).send(PAYLOAD);

        assertThat(orderService.received()).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/v1/payment-events");
            assertThat(request.token()).isEqualTo(TOKEN);
            assertThat(request.contentType()).startsWith("application/json");
            assertThat(request.body()).isEqualTo(PAYLOAD);
        });
    }

    @Test
    void trailingSlashDoesNotDoubleThePathSeparator() {
        client(orderService.url() + "/").send(PAYLOAD);

        assertThat(orderService.received()).singleElement()
                .satisfies(request -> assertThat(request.path()).isEqualTo("/v1/payment-events"));
    }

    @Test
    void refusedConnectionIsUnavailable() {
        SendResult result = client("http://localhost:" + DeadGateway.closedPort()).send(PAYLOAD);

        assertThat(result).isEqualTo(new SendResult(Kind.UNAVAILABLE, "CONNECT_FAILED"));
    }

    @Test
    void readTimeoutIsUnavailable() {
        orderService.delay(Duration.ofSeconds(3));

        SendResult result = client(orderService.url()).send(PAYLOAD);

        assertThat(result).isEqualTo(new SendResult(Kind.UNAVAILABLE, "TIMEOUT"));
    }

    @Test
    void disconnectWithoutResponseIsUnavailable() {
        orderService.disconnect();

        SendResult result = client(orderService.url()).send(PAYLOAD);

        assertThat(result).isEqualTo(new SendResult(Kind.UNAVAILABLE, "IO_ERROR"));
        assertThat(orderService.received()).hasSize(1);
    }

    /** 상태 코드를 받은 뒤 본문이 멈춰도 매달리지 않는다. */
    @Test
    void stalledBodyDoesNotHang() {
        orderService.stallBody();
        OrderEventClient client = client(orderService.url());

        SendResult result = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> client.send(PAYLOAD));

        assertThat(result).isEqualTo(new SendResult(Kind.ACCEPTED, "HTTP_200"));
    }

    /**
     * 연결 시간 초과는 읽기 시간 초과와 달리 CONNECT_FAILED다. 바인드만 하고 listen하지 않는 소켓에 연결하면 macOS에서는
     * 거부 없이 시간이 초과된다. 다른 OS처럼 거부되는 환경에서는 전제가 없으므로 건너뛴다.
     */
    @Test
    void connectTimeoutIsConnectFailed() throws IOException {
        try (Socket unlistening = new Socket()) {
            unlistening.bind(new InetSocketAddress("127.0.0.1", 0));
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", unlistening.getLocalPort());
            try (Socket probe = new Socket()) {
                assumeThat(catchThrowable(() -> probe.connect(address, 300)))
                        .isInstanceOf(SocketTimeoutException.class);
            }

            SendResult result = client("http://127.0.0.1:" + address.getPort()).send(PAYLOAD);

            assertThat(result).isEqualTo(new SendResult(Kind.UNAVAILABLE, "CONNECT_FAILED"));
        }
    }

    @Test
    void urlWithoutTokenFailsStartup() {
        new ApplicationContextRunner().withUserConfiguration(PropertiesOnly.class)
                .withPropertyValues("payment.outbox.order-service-url=http://localhost:8070",
                        "payment.outbox.order-service-token= ")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("payment.outbox.order-service-token"));
    }

    @Test
    void blankUrlIsDisabledAndTokenIsMasked() {
        new ApplicationContextRunner().withUserConfiguration(PropertiesOnly.class).run(context -> {
            OutboxProperties properties = context.getBean(OutboxProperties.class);
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.connectTimeout()).isEqualTo(Duration.ofMillis(300));
            assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(2));
        });
        OutboxProperties configured = properties("http://localhost:8070/", Duration.ofSeconds(2));

        assertThat(configured.enabled()).isTrue();
        assertThat(configured.orderServiceUrl()).isEqualTo("http://localhost:8070");
        assertThat(configured.toString()).doesNotContain(TOKEN);
    }
}

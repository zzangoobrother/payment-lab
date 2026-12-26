package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Autowired;

/** 지표 노출(설계 5.1, 5.6). 실제 HTTP로 결제 포트와 관리 포트를 각각 부른다. */
// 테스트에서는 지표 내보내기가 기본으로 꺼지므로 켜야 Prometheus 경로가 생긴다
@AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MetricsEndpointTest extends IntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    int serverPort;
    @LocalManagementPort
    int managementPort;
    @Autowired
    Environment environment;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Test
    void prometheusIsServedOnlyOnManagementPort() throws Exception {
        assertThat(managementPort).isNotEqualTo(serverPort);
        for (String path : new String[] {"/actuator/prometheus", "/actuator/health"}) {
            assertThat(get(managementPort, path).statusCode()).as("관리 포트 %s", path).isEqualTo(200);
            assertThat(get(serverPort, path).statusCode()).as("결제 포트 %s", path).isEqualTo(404);
        }
    }

    /** 지표에는 인증이 없어 로컬 바인딩이 유일한 경계다. */
    @Test
    void managementServerBindsToLoopbackOnly() {
        assertThat(environment.getProperty("management.server.address")).isEqualTo("127.0.0.1");
    }

    @Test
    void otherEndpointsStayClosed() throws Exception {
        for (String path : new String[] {"/actuator/env", "/actuator/metrics", "/actuator/heapdump"}) {
            assertThat(get(managementPort, path).statusCode()).as(path).isEqualTo(404);
        }
    }

    @Test
    void httpHistogramHasTargetBoundary() throws Exception {
        // 없는 결제의 조회도 같은 경로 템플릿으로 기록된다
        HttpResponse<String> lookup = send(request(serverPort, "/v1/payments/999999")
                .headers(TestCallers.headers(TestCallers.MEMBER)));
        assertThat(lookup.statusCode()).isEqualTo(404);

        assertThat(scrape().lines()
                .filter(line -> line.startsWith("http_server_requests_seconds_bucket"))
                .filter(line -> line.contains("uri=\"/v1/payments/{id}\"")))
                .anyMatch(line -> line.contains("le=\"0.5\""));
    }

    @Test
    void poolMetricsAreExposed() throws Exception {
        assertThat(scrape())
                .contains("hikaricp_connections_pending")
                .contains("hikaricp_connections_acquire_seconds_bucket");
    }

    /** 한 번도 쓰이지 않은 조합도 첫 수집부터 버킷이 있어야 첫 사건의 증가가 보인다. */
    @Test
    void unusedAttemptTimersAreExposedWithBuckets() throws Exception {
        String scraped = scrape();

        for (String name : new String[] {"payment_attempt_call_seconds", "payment_recovery_duration_seconds"}) {
            assertThat(scraped.lines()
                    .filter(line -> line.startsWith(name + "_bucket"))
                    .filter(line -> line.contains("provider=\"B\"") && line.contains("operation=\"CANCEL\"")))
                    .as(name)
                    .isNotEmpty();
        }
    }

    private String scrape() throws IOException, InterruptedException {
        HttpResponse<String> response = get(managementPort, "/actuator/prometheus");
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        return send(request(port, path));
    }

    private HttpRequest.Builder request(int port, String path) {
        // 관리 포트는 127.0.0.1에만 묶이므로 localhost 대신 주소를 그대로 쓴다
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(TIMEOUT);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}

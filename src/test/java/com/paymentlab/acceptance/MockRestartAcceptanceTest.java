package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.IntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mock 재시작 인수 테스트. 공유 Mock을 재시작하면 매핑 포트가 바뀌어 기존 Spring 컨텍스트가 옛 주소를 쓰고
 * 메모리 통계와 Mock 시계도 초기화되므로, 공유 Mock은 건드리지 않는다.
 * Spring 컨텍스트 없이 공유 MySQL의 전용 데이터베이스(mockpg_restart)를 쓰는 전용 Mock 컨테이너 두 개를 차례로 띄운다.
 */
class MockRestartAcceptanceTest {

    private static final int MOCK_PORT = 8090;
    private static final String DATABASE = "mockpg_restart";
    private static final String REQUEST_ID = "restart-req-1";
    private static final long AMOUNT = 80_000;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void mockRestartKeepsApprovalForInquiry() throws Exception {
        dropDatabase();
        GenericContainer<?> mockA = newMock();
        GenericContainer<?> mockB = null;
        try {
            mockA.start();
            Instant requestedAt = Instant.now();
            JsonNode approved = exchange(mockA, HttpRequest.newBuilder()
                    .uri(uri(mockA, "/v1/authorizations"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"requestId\":\"" + REQUEST_ID + "\",\"amount\":"
                            + AMOUNT + ",\"authToken\":\"mock-approve\",\"requestedAt\":\"" + requestedAt + "\"}")));
            assertThat(approved.get("status").stringValue()).isEqualTo("APPROVED");
            String extTxId = approved.get("extTxId").stringValue();

            // A를 완전히 종료한 뒤 같은 DB로 B를 띄운다(포트·메모리 상태는 모두 새로 시작)
            mockA.stop();
            mockB = newMock();
            mockB.start();

            JsonNode inquiry = exchange(mockB, HttpRequest.newBuilder()
                    .uri(uri(mockB, "/v1/authorizations/" + REQUEST_ID + "?requestedAt=" + requestedAt)).GET());
            assertThat(inquiry.get("status").stringValue()).isEqualTo("APPROVED");
            assertThat(inquiry.get("extTxId").stringValue()).isEqualTo(extTxId);
            assertThat(inquiry.get("amount").longValue()).isEqualTo(AMOUNT);

            JsonNode stats = exchange(mockB, HttpRequest.newBuilder().uri(uri(mockB, "/admin/stats")).GET());
            assertThat(stats.get("authorizeCalls").longValue()).isZero();
            assertThat(stats.get("inquireCalls").longValue()).isEqualTo(1);
            assertThat(rowCount()).isEqualTo(1);
        } finally {
            mockA.stop();
            if (mockB != null) {
                mockB.stop();
            }
            dropDatabase();
        }
    }

    /** IntegrationTest의 공유 Mock과 같은 이미지·설정이되 전용 DB를 쓰고 관리용 API는 켜지 않는다. */
    private GenericContainer<?> newMock() {
        Path mockDir = Path.of(System.getProperty("mockpg.dir"));
        return new GenericContainer<>(new ImageFromDockerfile()
                .withFileFromPath("Dockerfile", mockDir.resolve("Dockerfile"))
                .withFileFromPath("build/libs/mock-gateway.jar", mockDir.resolve("build/libs/mock-gateway.jar")))
                .withNetwork(IntegrationTest.sharedNetwork())
                .withExposedPorts(MOCK_PORT)
                .withEnv("MOCKPG_DB_URL", "jdbc:mysql://mysql:3306/" + DATABASE + "?createDatabaseIfNotExist=true")
                .withEnv("MOCKPG_DB_USERNAME", "root")
                .withEnv("MOCKPG_DB_PASSWORD", IntegrationTest.sharedMysql().getPassword())
                .withEnv("MOCKPG_AUTHORIZATION_WINDOW", "5m")
                .waitingFor(Wait.forHttp("/admin/stats").forStatusCode(200));
    }

    private static URI uri(GenericContainer<?> mock, String path) {
        return URI.create("http://" + mock.getHost() + ":" + mock.getMappedPort(MOCK_PORT) + path);
    }

    private JsonNode exchange(GenericContainer<?> mock, HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = client.send(request.timeout(TIMEOUT).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("응답 본문: %s", response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    /** 공유 MySQL의 root로 접속한다(데이터베이스 이름은 기본 접속 대상을 바꿔 지정). */
    private java.sql.Connection connect(String database) throws Exception {
        String url = IntegrationTest.sharedMysql().getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
        return DriverManager.getConnection(url, "root", IntegrationTest.sharedMysql().getPassword());
    }

    private long rowCount() throws Exception {
        try (var connection = connect(DATABASE);
                var statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT COUNT(*) FROM mock_authorization")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void dropDatabase() throws Exception {
        try (var connection = connect("mysql"); var statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE);
        }
    }
}

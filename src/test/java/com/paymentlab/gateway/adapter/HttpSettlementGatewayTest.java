package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.AcquisitionSubmitResult.Accepted;
import com.paymentlab.gateway.port.AcquisitionSubmitResult.Rejected;
import com.paymentlab.gateway.port.AcquisitionSubmitResult.Unknown;
import com.paymentlab.gateway.port.SettlementFileResult;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.DefaultResponseCreator;
import org.springframework.web.client.RestClient;

class HttpSettlementGatewayTest {

    private static final String BASE_URL = "http://pg-a.test";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final AcquisitionSubmission PURCHASE =
            new AcquisitionSubmission("A", "ACQ-1", "PURCHASE", "ext-1", null, 1_000, "M001", DAY);
    private static final MediaType CSV = MediaType.parseMediaType("text/csv;charset=UTF-8");
    private static final long MAX_BYTES = 8;

    private static DefaultResponseCreator json(HttpStatus status, String body) {
        return withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static AcquisitionSubmitResult submit(DefaultResponseCreator response) {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE_URL + "/v1/acquisitions")).andExpect(method(HttpMethod.POST))
                .andRespond(response);
        return new HttpSettlementGateway(Map.of("A", builder.build())).submit(PURCHASE);
    }

    private static AcquisitionSubmitResult submitBody(String body) {
        return submit(json(HttpStatus.OK, body));
    }

    private static SettlementFileResult download(DefaultResponseCreator response) {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE_URL + "/v1/settlement-files/transactions?businessDate=2026-12-16"))
                .andExpect(method(HttpMethod.GET)).andRespond(response);
        return new HttpSettlementGateway(Map.of("A", builder.build()))
                .download("A", "transactions", DAY, MAX_BYTES);
    }

    @Test
    void timeoutsDefaultToAuthorizationValuesAndMustBePositive() {
        SettlementGatewayProperties defaults = new SettlementGatewayProperties(null, null);
        assertThat(defaults.connectTimeout()).isEqualTo(GatewayProperties.Provider.DEFAULT_CONNECT_TIMEOUT);
        assertThat(defaults.readTimeout()).isEqualTo(GatewayProperties.Provider.DEFAULT_READ_TIMEOUT);
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofMillis(-1)}) {
            assertThatThrownBy(() -> new SettlementGatewayProperties(invalid, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("connect-timeout");
            assertThatThrownBy(() -> new SettlementGatewayProperties(null, invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("read-timeout");
        }
    }

    @Test
    void sendsContractFields() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE_URL + "/v1/acquisitions"))
                .andExpect(jsonPath("$.requestId").value("ACQ-2"))
                .andExpect(jsonPath("$.kind").value("REFUND"))
                .andExpect(jsonPath("$.originalExtTxId").value("ext-1"))
                .andExpect(jsonPath("$.cancelExtTxId").value("ext-c"))
                .andExpect(jsonPath("$.amount").value(1_000))
                .andExpect(jsonPath("$.merchantId").value("M001"))
                .andExpect(jsonPath("$.businessDate").value("2026-12-16"))
                .andRespond(json(HttpStatus.OK,
                        "{\"requestId\":\"ACQ-2\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-12-16\"}"));

        new HttpSettlementGateway(Map.of("A", builder.build())).submit(
                new AcquisitionSubmission("A", "ACQ-2", "REFUND", "ext-1", "ext-c", 1_000, "M001", DAY));

        server.verify();
    }

    @Test
    void acceptedAndRejectedBodiesAreConfirmed() {
        assertThat(submitBody("{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"rejectCode\":null,"
                + "\"acquisitionDate\":\"2026-12-17\"}")).isEqualTo(new Accepted(DAY.plusDays(1)));
        assertThat(submitBody("{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\",\"rejectCode\":\"ALREADY_CANCELED\","
                + "\"acquisitionDate\":null}")).isEqualTo(new Rejected("ALREADY_CANCELED"));
        String code64 = "X".repeat(64);
        assertThat(submitBody("{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\",\"rejectCode\":\"" + code64 + "\"}"))
                .isEqualTo(new Rejected(code64));
    }

    @Test
    void contractViolatingBodyIsUnknown() {
        String[] bodies = {
                "",
                "not-json",
                "[]",
                "{\"requestId\":\"ACQ-2\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-12-16\"}",
                "{\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-12-16\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"WEIRD\"}",
                "{\"requestId\":\"ACQ-1\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"rejectCode\":\"X\",\"acquisitionDate\":\"2026-12-16\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"20261216\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"+10000-01-01\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"-0001-01-01\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-1-1\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-02-30\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":20261216}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\",\"rejectCode\":\" \"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\",\"rejectCode\":\"" + "X".repeat(65) + "\"}",
                "{\"requestId\":\"ACQ-1\",\"status\":\"REJECTED\",\"rejectCode\":\"X\",\"acquisitionDate\":\"2026-12-16\"}",
        };
        for (String body : bodies) {
            assertThat(submitBody(body)).as("body=%s", body).isInstanceOf(Unknown.class);
        }
        assertThat(submit(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN)
                .body("{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-12-16\"}")))
                .isInstanceOf(Unknown.class);
    }

    @Test
    void non200AndTimeoutAndOversizedBodyAreUnknown() throws IOException {
        String valid = "{\"requestId\":\"ACQ-1\",\"status\":\"ACCEPTED\",\"acquisitionDate\":\"2026-12-16\"}";
        for (HttpStatus status : new HttpStatus[] {HttpStatus.CREATED, HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT,
                HttpStatus.INTERNAL_SERVER_ERROR}) {
            assertThat(submit(json(status, valid))).as("status=%s", status).isInstanceOf(Unknown.class);
        }
        String oversized = valid + " ".repeat(16 * 1024);
        assertThat(submitBody(oversized)).isEqualTo(new Unknown("RESPONSE_TOO_LARGE"));
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()),
                    Duration.ofMillis(300), Duration.ofMillis(200)));

            assertThat(new HttpSettlementGateway(Map.of("A", client)).submit(PURCHASE))
                    .isEqualTo(new Unknown("RESPONSE_TIMEOUT", true));
            assertThat(new HttpSettlementGateway(Map.of("A", client))
                    .download("A", "transactions", DAY, MAX_BYTES))
                    .isInstanceOf(SettlementFileResult.Unavailable.class);
        }
    }

    @Test
    void connectionFailureIsUnknownWithNoResponseButUnparsableBodyIsNot() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        // 연결 거부
        assertThat(submitTo(closedPort)).isEqualTo(new Unknown("COMMUNICATION_ERROR", true));
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            assertThat(submitTo(socket.getLocalPort())).isEqualTo(new Unknown("RESPONSE_TIMEOUT", true));
        }
        for (AcquisitionSubmitResult responded : new AcquisitionSubmitResult[] {submitBody("not-json"),
                submit(json(HttpStatus.INTERNAL_SERVER_ERROR, "{}"))}) {
            assertThat(responded).isInstanceOfSatisfying(Unknown.class,
                    unknown -> assertThat(unknown.noResponse()).isFalse());
        }
    }

    @Test
    void readTimeoutStaysNoResponse() throws IOException {
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()),
                    Duration.ofMillis(300), Duration.ofMillis(200)));
            HttpSettlementGateway gateway = new HttpSettlementGateway(Map.of("A", client));

            assertThat(gateway.submit(PURCHASE)).isEqualTo(new Unknown("RESPONSE_TIMEOUT", true));
            assertThat(gateway.download("A", "transactions", DAY, MAX_BYTES))
                    .isEqualTo(new SettlementFileResult.Unavailable("RESPONSE_TIMEOUT"));
        }
    }

    private static AcquisitionSubmitResult submitTo(int port) {
        RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                URI.create("http://localhost:" + port), Duration.ofMillis(300), Duration.ofMillis(200)));
        return new HttpSettlementGateway(Map.of("A", client)).submit(PURCHASE);
    }

    @Test
    void onlyExactRequestIdConflictBodyOf409IsRejected() {
        String conflict = "{\"code\":\"REQUEST_ID_CONFLICT\"}";
        assertThat(submit(json(HttpStatus.CONFLICT, conflict))).isEqualTo(new Rejected("REQUEST_ID_CONFLICT"));

        String[] bodies = {
                "",
                "not-json",
                "[]",
                "{}",
                "{\"code\":\"OTHER\"}",
                "{\"code\":\"request_id_conflict\"}",
                "{\"code\":1}",
                conflict + " x",
                conflict + " ".repeat(16 * 1024),
        };
        for (String body : bodies) {
            assertThat(submit(json(HttpStatus.CONFLICT, body))).as("body=%s", body).isInstanceOf(Unknown.class);
        }
        assertThat(submit(withStatus(HttpStatus.CONFLICT).contentType(MediaType.TEXT_PLAIN).body(conflict)))
                .isInstanceOf(Unknown.class);
        // 409가 아니면 같은 본문이어도 확정하지 않는다
        for (HttpStatus status : new HttpStatus[] {HttpStatus.OK, HttpStatus.BAD_REQUEST,
                HttpStatus.INTERNAL_SERVER_ERROR}) {
            assertThat(submit(json(status, conflict))).as("status=%s", status).isInstanceOf(Unknown.class);
        }
    }

    @Test
    void downloadReturnsBytesOnlyFor200Csv() {
        byte[] atLimit = "12345678".getBytes(StandardCharsets.UTF_8);
        SettlementFileResult result = download(withStatus(HttpStatus.OK).contentType(CSV).body(atLimit));
        assertThat(result).isInstanceOfSatisfying(SettlementFileResult.Downloaded.class,
                downloaded -> assertThat(downloaded.content()).isEqualTo(atLimit));

        assertThat(download(withStatus(HttpStatus.OK).contentType(CSV).body("123456789")))
                .isInstanceOf(SettlementFileResult.TooLarge.class);
        for (HttpStatus status : new HttpStatus[] {HttpStatus.CONFLICT, HttpStatus.INTERNAL_SERVER_ERROR}) {
            assertThat(download(withStatus(status).contentType(CSV).body("x"))).as("status=%s", status)
                    .isInstanceOf(SettlementFileResult.Unavailable.class);
        }
        assertThat(download(json(HttpStatus.OK, "{}"))).isInstanceOf(SettlementFileResult.Unavailable.class);
        assertThat(download(withStatus(HttpStatus.OK).body("x"))).isInstanceOf(SettlementFileResult.Unavailable.class);
    }
}

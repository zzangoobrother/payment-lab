package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.shared.money.Money;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.DefaultResponseCreator;
import org.springframework.web.client.RestClient;

class HttpPaymentGatewayTest {

    private static final String BASE_URL = "http://pg-a.test";
    private static final String URL = BASE_URL + "/v1/authorizations";
    private static final AuthorizationRequest REQUEST =
            new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1",
                    Instant.parse("2026-12-18T00:00:00Z"));

    private final RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final HttpPaymentGateway gateway = new HttpPaymentGateway(Map.of("A", builder.build()));

    private GatewayResult call(DefaultResponseCreator response) {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(requestTo(URL)).andRespond(response);
        return new HttpPaymentGateway(Map.of("A", b.build())).authorize(REQUEST);
    }

    private static DefaultResponseCreator json(HttpStatus status, String body) {
        return withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private GatewayResult callJson(String body) {
        return call(json(HttpStatus.OK, body));
    }

    private void assertUnknown(GatewayResult result, String reason) {
        assertThat(result).isEqualTo(new Unknown(reason));
    }

    private void assertJsonUnknown(String body, String reason) {
        assertThat(callJson(body)).as("body=%s", body).isEqualTo(new Unknown(reason));
    }

    private static byte[] bytes(String prefix, int[] raw, String suffix) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(prefix.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (int b : raw) {
            out.write(b);
        }
        out.writeBytes(suffix.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    @Test
    void invalidUtf8InsideExtTxIdBecomesUnknown() {
        for (int[] raw : new int[][] {{0xC3, 0x28}, {0xFF}}) {
            byte[] body = bytes("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-", raw, "-1\"}");
            assertUnknown(call(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(body)),
                    "INVALID_ENCODING");
        }
    }

    @Test
    void invalidUtf8InsideDeclineCodeBecomesUnknown() {
        for (int[] raw : new int[][] {{0xC3, 0x28}, {0xFF}}) {
            byte[] body = bytes("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"X", raw, "Y\"}");
            assertUnknown(call(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(body)),
                    "INVALID_ENCODING");
        }
    }

    @Test
    void approvedBodyBecomesApproved() {
        assertThat(callJson("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-000001\"}"))
                .isEqualTo(new Approved("A-000001"));
    }

    @Test
    void declinedBodyBecomesDeclined() {
        assertThat(callJson("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"CARD_DECLINED\"}"))
                .isEqualTo(new Declined("CARD_DECLINED"));
    }

    @Test
    void oppositeFieldNullOrAbsentStillConfirms() {
        assertThat(callJson("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"declineCode\":null}"))
                .isEqualTo(new Approved("A-1"));
        assertThat(callJson("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"X\",\"extTxId\":null}"))
                .isEqualTo(new Declined("X"));
    }

    @Test
    void extTxIdBoundaryIs64Chars() {
        String id64 = "A".repeat(64);
        assertThat(callJson("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"" + id64 + "\"}"))
                .isEqualTo(new Approved(id64));
    }

    @Test
    void invalidResponseIsUnknown() {
        assertThat(callJson("")).isEqualTo(new Unknown("EMPTY_BODY"));
        // requestId 누락·불일치·대소문자 차이
        assertJsonUnknown("{\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}", "REQUEST_ID_MISMATCH");
        assertJsonUnknown("{\"requestId\":\"other\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}", "REQUEST_ID_MISMATCH");
        assertJsonUnknown("{\"requestId\":\"R-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}", "REQUEST_ID_MISMATCH");
        // status 이상
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"WEIRD\"}", "UNKNOWN_STATUS_VALUE");
        assertJsonUnknown("{\"requestId\":\"r-1\"}", "UNKNOWN_STATUS_VALUE");
        // extTxId
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"APPROVED\"}", "INVALID_EXT_TX_ID");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":null}", "INVALID_EXT_TX_ID");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"   \"}", "INVALID_EXT_TX_ID");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"" + "A".repeat(65) + "\"}",
                "INVALID_EXT_TX_ID");
        // declineCode
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"DECLINED\"}", "INVALID_DECLINE_CODE");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\" \"}", "INVALID_DECLINE_CODE");
    }

    @Test
    void nonStringFieldsAreInvalidFieldType() {
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":123}", "INVALID_FIELD_TYPE");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":false}", "INVALID_FIELD_TYPE");
        assertJsonUnknown("{\"requestId\":1,\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}", "INVALID_FIELD_TYPE");
        assertJsonUnknown("{\"requestId\":\"r-1\",\"status\":1,\"extTxId\":\"A-1\"}", "INVALID_FIELD_TYPE");
    }

    @Test
    void duplicateKeysAreMalformed() {
        assertJsonUnknown(
                "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"status\":\"DECLINED\",\"declineCode\":\"X\"}",
                "MALFORMED_BODY");
        assertJsonUnknown(
                "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"extTxId\":\"A-2\"}",
                "MALFORMED_BODY");
    }

    @Test
    void nonObjectOrNonJsonBodyIsMalformed() {
        assertJsonUnknown("[]", "MALFORMED_BODY");
        assertJsonUnknown("\"APPROVED\"", "MALFORMED_BODY");
        assertJsonUnknown("not-json", "MALFORMED_BODY");
    }

    @Test
    void conflictingResultFieldsAreUnknown() {
        assertJsonUnknown(
                "{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"extTxId\":\"A-1\",\"declineCode\":\"X\"}",
                "CONFLICTING_RESULT_FIELDS");
        assertJsonUnknown(
                "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"declineCode\":\"X\"}",
                "CONFLICTING_RESULT_FIELDS");
    }

    @Test
    void invalidContentTypeIsUnknown() {
        String ok = "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}";
        assertUnknown(call(withStatus(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE, "bad").body(ok)),
                "INVALID_CONTENT_TYPE");
        assertUnknown(call(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(ok)),
                "INVALID_CONTENT_TYPE");
        assertUnknown(call(withStatus(HttpStatus.OK).body(ok)), "INVALID_CONTENT_TYPE");
        assertThat(call(withStatus(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=UTF-8").body(ok)))
                .isEqualTo(new Approved("A-1"));
    }

    @Test
    void unexpectedStatusIsUnknown() {
        String valid = "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}";
        for (HttpStatus status : new HttpStatus[] {HttpStatus.FOUND, HttpStatus.MOVED_PERMANENTLY,
                HttpStatus.CREATED, HttpStatus.ACCEPTED, HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT,
                HttpStatus.INTERNAL_SERVER_ERROR}) {
            assertThat(call(json(status, valid))).as("status=%s", status)
                    .isEqualTo(new Unknown("UNEXPECTED_HTTP_STATUS"));
        }
    }

    @Test
    void connectionRefusedIsUnknown() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                URI.create("http://localhost:" + closedPort), Duration.ofMillis(300), Duration.ofSeconds(2)));

        assertUnknown(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST), "COMMUNICATION_ERROR");
    }

    @Test
    void readTimeoutIsUnknown() throws IOException {
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()),
                    Duration.ofMillis(300), Duration.ofMillis(200)));

            assertUnknown(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST), "COMMUNICATION_ERROR");
        }
    }

    @Test
    void sendsRequestIdAmountAndToken() {
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.requestId").value("r-1"))
                .andExpect(jsonPath("$.amount").value(1000))
                .andExpect(jsonPath("$.authToken").value("mock-token-1"))
                .andExpect(jsonPath("$.requestedAt").value("2026-12-18T00:00:00Z"))
                .andRespond(json(HttpStatus.OK, "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-000001\"}"));

        gateway.authorize(REQUEST);

        server.verify();
    }

    @Test
    void unconfiguredProviderIsConfigurationBug() {
        AuthorizationRequest other = new AuthorizationRequest("Z", "r-1", Money.won(1000), "t", Instant.parse("2026-12-18T00:00:00Z"));
        assertThatThrownBy(() -> gateway.authorize(other)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void gatewayRequestToStringMasksAuthToken() {
        String text = new HttpPaymentGateway.GatewayRequest("r-1", 1000, "mock-token-1", Instant.parse("2026-12-18T00:00:00Z")).toString();

        assertThat(text).doesNotContain("mock-token-1").contains("****").contains("r-1").contains("1000");
    }
}

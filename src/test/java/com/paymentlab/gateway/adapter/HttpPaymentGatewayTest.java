package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.InquiryResult.Failed;
import com.paymentlab.gateway.port.InquiryResult.NotFound;
import com.paymentlab.gateway.port.InquiryResult.NotFoundFinal;
import com.paymentlab.gateway.port.InquiryResult.Pending;
import com.paymentlab.shared.money.Money;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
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

    // ---- 조회(inquire) ----

    private static final InquiryRequest INQUIRY =
            new InquiryRequest("A", "r-1", Instant.parse("2026-12-16T01:00:00.123456Z"));
    private static final String INQUIRY_URL = BASE_URL + "/v1/authorizations/r-1";

    private InquiryResult inquire(DefaultResponseCreator response) {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(method(HttpMethod.GET)).andRespond(response);
        return new HttpPaymentGateway(Map.of("A", b.build())).inquire(INQUIRY);
    }

    private InquiryResult inquireJson(String body) {
        return inquire(json(HttpStatus.OK, body));
    }

    private void assertInquiryFailed(String body, String reason) {
        assertThat(inquireJson(body)).as("body=%s", body).isEqualTo(new Failed(reason));
    }

    @Test
    void inquiryApprovedWithAmount() {
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\","
                + "\"declineCode\":null,\"amount\":80000}"))
                .isEqualTo(new InquiryResult.Approved("A-1", Money.won(80000)));
        // 미사용 필드가 아예 없어도 null과 같게 취급한다
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"amount\":1}"))
                .isEqualTo(new InquiryResult.Approved("A-1", Money.won(1)));
    }

    @Test
    void inquiryDeclinedWithAmount() {
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"extTxId\":null,"
                + "\"declineCode\":\"CARD_DECLINED\",\"amount\":80000}"))
                .isEqualTo(new InquiryResult.Declined("CARD_DECLINED", Money.won(80000)));
    }

    @Test
    void inquiryNotFoundNotFoundFinalPending() {
        String nulls = ",\"extTxId\":null,\"declineCode\":null,\"amount\":null}";
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\"" + nulls)).isEqualTo(new NotFound());
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND_FINAL\"" + nulls))
                .isEqualTo(new NotFoundFinal());
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"PENDING\"" + nulls)).isEqualTo(new Pending());
        assertThat(inquireJson("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\"}")).isEqualTo(new NotFound());
    }

    @Test
    void inquiryMissingOrNonIntegerAmountIsFailed() {
        String head = "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"";
        assertInquiryFailed(head + "}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":null}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":80000.5}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":80000.0}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":0}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":-1}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":9223372036854775808}", "INVALID_AMOUNT");
        assertInquiryFailed(head + ",\"amount\":\"80000\"}", "INVALID_FIELD_TYPE");
        assertInquiryFailed(head + ",\"amount\":true}", "INVALID_FIELD_TYPE");
        assertInquiryFailed(head + ",\"amount\":{}}", "INVALID_FIELD_TYPE");
        String declined = "{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"X\"";
        assertInquiryFailed(declined + "}", "INVALID_AMOUNT");
        assertInquiryFailed(declined + ",\"amount\":\"1\"}", "INVALID_FIELD_TYPE");
    }

    @Test
    void inquiryConflictingFieldsIsFailed() {
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\",\"amount\":1000}", "CONFLICTING_RESULT_FIELDS");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND_FINAL\",\"extTxId\":\"A-1\"}", "CONFLICTING_RESULT_FIELDS");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"PENDING\",\"declineCode\":\"X\"}", "CONFLICTING_RESULT_FIELDS");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"declineCode\":\"X\",\"amount\":1}",
                "CONFLICTING_RESULT_FIELDS");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"extTxId\":\"A-1\",\"declineCode\":\"X\",\"amount\":1}",
                "CONFLICTING_RESULT_FIELDS");
    }

    @Test
    void inquiryRequestIdMismatchIsFailed() {
        assertInquiryFailed("{\"requestId\":\"other\",\"status\":\"NOT_FOUND\"}", "REQUEST_ID_MISMATCH");
        assertInquiryFailed("{\"status\":\"NOT_FOUND\"}", "REQUEST_ID_MISMATCH");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"WEIRD\"}", "UNKNOWN_STATUS_VALUE");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"" + "A".repeat(65) + "\",\"amount\":1}",
                "INVALID_EXT_TX_ID");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":5,\"amount\":1}", "INVALID_FIELD_TYPE");
    }

    @Test
    void inquiryHttpErrorsAndMalformedAreFailed() {
        String valid = "{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\"}";
        assertThat(inquire(json(HttpStatus.INTERNAL_SERVER_ERROR, valid))).isEqualTo(new Failed("UNEXPECTED_HTTP_STATUS"));
        assertThat(inquire(json(HttpStatus.NOT_FOUND, valid))).isEqualTo(new Failed("UNEXPECTED_HTTP_STATUS"));
        assertThat(inquire(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(valid)))
                .isEqualTo(new Failed("INVALID_CONTENT_TYPE"));
        assertInquiryFailed("", "EMPTY_BODY");
        assertInquiryFailed("not-json", "MALFORMED_BODY");
        assertInquiryFailed("[]", "MALFORMED_BODY");
        assertInquiryFailed("{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\",\"status\":\"PENDING\"}", "MALFORMED_BODY");
        byte[] badUtf8 = bytes("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"X", new int[] {0xC3, 0x28}, "\"}");
        assertThat(inquire(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(badUtf8)))
                .isEqualTo(new Failed("INVALID_ENCODING"));
    }

    @Test
    void inquirySendsRequestedAtAsIsoUtc() {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(method(HttpMethod.GET))
                .andExpect(requestTo(org.hamcrest.Matchers.startsWith(INQUIRY_URL + "?requestedAt=")))
                // 쿼리 값은 인코딩된 채 전달되므로(':'는 %3A) 원문과 디코딩 결과를 모두 단언한다
                .andExpect(queryParam("requestedAt", "2026-12-16T01%3A00%3A00.123456Z"))
                .andExpect(r -> assertThat(java.net.URLDecoder.decode(r.getURI().getRawQuery(), StandardCharsets.UTF_8))
                        .isEqualTo("requestedAt=2026-12-16T01:00:00.123456Z"))
                .andRespond(json(HttpStatus.OK, "{\"requestId\":\"r-1\",\"status\":\"NOT_FOUND\"}"));

        assertThat(new HttpPaymentGateway(Map.of("A", b.build())).inquire(INQUIRY)).isEqualTo(new NotFound());

        s.verify();
    }

    @Test
    void inquiryUnconfiguredProviderIsConfigurationBug() {
        InquiryRequest other = new InquiryRequest("Z", "r-1", Instant.parse("2026-12-18T00:00:00Z"));
        assertThatThrownBy(() -> gateway.inquire(other)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void oversizedResponseIsUnknownOrFailed() {
        // 16KiB + 1: 유효한 JSON 앞부분 뒤에 공백을 채워 크기만 초과시킨다
        String head = "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\",\"amount\":1}";
        String tooLarge = head + " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1 - head.length());
        String exact = head + " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES - head.length());
        assertThat(tooLarge.getBytes(StandardCharsets.UTF_8)).hasSize(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1);
        assertThat(exact.getBytes(StandardCharsets.UTF_8)).hasSize(HttpPaymentGateway.MAX_RESPONSE_BYTES);

        assertUnknown(callJson(tooLarge), "RESPONSE_TOO_LARGE");
        assertThat(inquireJson(tooLarge)).isEqualTo(new Failed("RESPONSE_TOO_LARGE"));
        // 정확히 상한 크기는 허용한다
        assertThat(callJson(exact)).isEqualTo(new Approved("A-1"));
        assertThat(inquireJson(exact)).isEqualTo(new InquiryResult.Approved("A-1", Money.won(1)));
    }

    /** 헤더만 보내고 본문을 멈추는 서버로 호출하고, 제한 시간 안에 반환되는지 확인한다. */
    private <T> T callAgainstStalledBody(java.util.function.Function<HttpPaymentGateway, T> call) throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            AtomicBoolean stop = new AtomicBoolean();
            Thread serverThread = new Thread(() -> {
                try (Socket client = socket.accept()) {
                    // 요청 헤더 끝까지 읽은 뒤 응답 헤더와 본문 일부만 보내고 멈춘다(연결은 닫지 않는다)
                    java.io.InputStream in = client.getInputStream();
                    int matched = 0;
                    while (matched < 4) {
                        int b = in.read();
                        if (b < 0) {
                            return;
                        }
                        matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
                    }
                    java.io.OutputStream out = client.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n"
                            + "{\"requestId\":\"r-1\"").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    while (!stop.get()) {
                        Thread.sleep(50);
                    }
                } catch (IOException | InterruptedException ignored) {
                    // 테스트 종료 시 소켓이 닫히며 끝난다
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();
            try {
                RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                        URI.create("http://localhost:" + socket.getLocalPort()),
                        Duration.ofMillis(300), Duration.ofMillis(300)));
                HttpPaymentGateway stalled = new HttpPaymentGateway(Map.of("A", client));
                return assertTimeoutPreemptively(Duration.ofSeconds(5), () -> call.apply(stalled));
            } finally {
                stop.set(true);
            }
        }
    }

    @Test
    void bodyStallAfterHeadersIsTimedOut() throws Exception {
        GatewayResult authorization = callAgainstStalledBody(g -> g.authorize(REQUEST));
        assertUnknown(authorization, "COMMUNICATION_ERROR");
        InquiryResult inquiry = callAgainstStalledBody(g -> g.inquire(INQUIRY));
        assertThat(inquiry).isEqualTo(new Failed("COMMUNICATION_ERROR"));
    }
}

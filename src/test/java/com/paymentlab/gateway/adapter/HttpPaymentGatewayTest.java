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
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.InquiryResult.Failed;
import com.paymentlab.gateway.port.InquiryResult.NotFound;
import com.paymentlab.gateway.port.InquiryResult.NotFoundFinal;
import com.paymentlab.gateway.port.InquiryResult.Pending;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.DefaultResponseCreator;
import org.springframework.web.client.RestClient;

class HttpPaymentGatewayTest {

    private static final String BASE_URL = "http://pg-a.test";
    private static final String URL = BASE_URL + "/v1/authorizations";
    private static final AuthorizationRequest REQUEST =
            new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1",
                    Instant.parse("2026-12-18T00:00:00Z"), Channel.ONLINE);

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

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static RestClient clientTo(int port, Duration readTimeout) {
        return GatewayConfig.restClient(new GatewayProperties.Provider(
                URI.create("http://localhost:" + port), Duration.ofMillis(300), readTimeout));
    }

    /** 요청 전송 전 단계에서 주어진 예외를 던지는 클라이언트(분류 함수 검증용). */
    private static RestClient failingClient(IOException failure) {
        return RestClient.builder().baseUrl(BASE_URL)
                .requestFactory((uri, method) -> {
                    throw failure;
                }).build();
    }

    @Test
    void connectionRefusedIsNotSent() throws IOException {
        RestClient client = clientTo(closedPort(), Duration.ofSeconds(2));

        assertThat(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST))
                .isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
    }

    @Test
    void connectTimeoutIsNotSent() {
        // 네트워크 환경에 의존하지 않도록 HttpConnectTimeoutException을 직접 던지는 클라이언트로 분류만 검증한다
        RestClient client = failingClient(new HttpConnectTimeoutException("connect timed out"));

        assertThat(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST))
                .isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
    }

    @Test
    void unresolvedHostAndNoRouteAreNotSent() {
        for (IOException failure : new IOException[] {new UnknownHostException("h"), new NoRouteToHostException("h"),
                new ConnectException("refused")}) {
            assertThat(new HttpPaymentGateway(Map.of("A", failingClient(failure))).authorize(REQUEST))
                    .as(failure.getClass().getSimpleName())
                    .isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
        }
    }

    @Test
    void connectFailureWrappedInCauseChainIsNotSent() {
        RestClient client = failingClient(new IOException("wrapped", new ConnectException("refused")));

        assertThat(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST))
                .isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
    }

    @Test
    void plainHttpTimeoutIsUnknown() {
        // HttpConnectTimeoutException의 상위 타입이지만 연결 이후의 시간 초과일 수 있으므로 Unknown이다
        RestClient client = failingClient(new HttpTimeoutException("request timed out"));

        assertUnknown(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST), "RESPONSE_TIMEOUT");
    }

    @Test
    void connectFailureIsUnknownWhenDisabled() throws IOException {
        RestClient client = clientTo(closedPort(), Duration.ofSeconds(2));

        assertUnknown(new HttpPaymentGateway(Map.of("A", client), false).authorize(REQUEST), "COMMUNICATION_ERROR");
    }

    /** 200 헤더는 주되 본문을 읽을 때 연결 예외를 원인으로 가진 IOException을 던지는 클라이언트. */
    private static RestClient bodyReadFailureClient() {
        return RestClient.builder().baseUrl(BASE_URL)
                .requestFactory((uri, method) -> new MockClientHttpRequest(method, uri) {
                    @Override
                    protected ClientHttpResponse executeInternal() {
                        MockClientHttpResponse response = new MockClientHttpResponse(new byte[0], HttpStatus.OK) {
                            @Override
                            public InputStream getBody() throws IOException {
                                throw new IOException("body", new ConnectException("refused"));
                            }
                        };
                        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        return response;
                    }
                }).build();
    }

    @Test
    void failureAfterResponseStartedIsUnknownEvenWithConnectCause() {
        assertUnknown(new HttpPaymentGateway(Map.of("A", bodyReadFailureClient())).authorize(REQUEST),
                "COMMUNICATION_ERROR");
    }

    @Test
    void httpTimeoutWithConnectCauseIsUnknown() {
        // 순서 고정: HttpTimeoutException을 먼저 만나면 하위 원인이 연결 예외여도 Unknown이다
        RestClient client = failingClient(new HttpTimeoutException("request timed out") {
            @Override
            public synchronized Throwable getCause() {
                return new ConnectException("refused");
            }
        });

        assertUnknown(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST), "RESPONSE_TIMEOUT");
    }

    @Test
    void circularCauseChainTerminates() {
        IOException a = new IOException("a");
        IOException b = new IOException("b", a);
        a.initCause(b);

        assertThat(HttpPaymentGateway.isBeforeConnection(a)).isFalse();
    }

    /** 요청을 받은 서버 측 관찰 결과. */
    private record ServerSide(int requests, String requestLine) {
    }

    /** 수신한 POST를 처리한 뒤 응답 없이 연결을 닫는 로컬 서버를 띄우고 어댑터 호출 결과와 서버 관찰을 돌려준다. */
    private GatewayResult authorizeAgainstClosingServer(boolean readWholeBody, java.util.concurrent.atomic.AtomicReference<ServerSide> observed)
            throws Exception {
        AtomicInteger requests = new AtomicInteger();
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (ServerSocket socket = new ServerSocket(0)) {
            Future<String> serverWork = executor.submit(() -> {
                String received = "";
                while (true) {
                    try (Socket client = socket.accept()) {
                        InputStream in = client.getInputStream();
                        if (!readWholeBody) {
                            if (in.read() >= 0) {
                                requests.incrementAndGet();
                            }
                            continue;
                        }
                        // 헤더를 끝까지 읽고 Content-Length만큼 본문을 읽는다
                        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
                        int matched = 0;
                        while (matched < 4) {
                            int b = in.read();
                            if (b < 0) {
                                break;
                            }
                            head.write(b);
                            matched = b == (matched % 2 == 0 ? '\r' : '\n') ? matched + 1 : (b == '\r' ? 1 : 0);
                        }
                        String headers = head.toString(StandardCharsets.UTF_8);
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("(?i)content-length: *(\\d+)").matcher(headers);
                        if (m.find()) {
                            received = new String(in.readNBytes(Integer.parseInt(m.group(1))), StandardCharsets.UTF_8);
                        } else {
                            // 길이를 모르는 본문은 chunked로 오므로 종료 청크(0)까지 읽는다
                            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
                            while (!body.toString(StandardCharsets.UTF_8).endsWith("\r\n0\r\n\r\n")) {
                                int b = in.read();
                                if (b < 0) {
                                    break;
                                }
                                body.write(b);
                            }
                            received = body.toString(StandardCharsets.UTF_8);
                        }
                        requests.incrementAndGet();
                        return received;
                    }
                }
            });
            RestClient client = clientTo(socket.getLocalPort(), Duration.ofSeconds(2));

            GatewayResult result = new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST);

            if (readWholeBody) {
                String body = serverWork.get(5, TimeUnit.SECONDS);
                observed.set(new ServerSide(requests.get(), body));
            } else {
                serverWork.cancel(true);
                observed.set(new ServerSide(requests.get(), ""));
            }
            return result;
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void connectionClosedAfterRequestIsUnknownAndNotRetried() throws Exception {
        // 요청 첫 바이트만 읽고 닫는 서버. 연결 이후의 실패이므로 Unknown이다
        var observed = new AtomicReference<ServerSide>();

        GatewayResult result = authorizeAgainstClosingServer(false, observed);

        assertUnknown(result, "COMMUNICATION_ERROR");
        assertThat(observed.get().requests()).isEqualTo(1);
    }

    @Test
    void responseLostAfterFullBodyReceivedIsUnknownAndPostIsNotRetried() throws Exception {
        // 본문 전체를 읽고 requestId를 확인한 뒤 응답 없이 닫는다. 요청 수신 1회, 결과 Unknown
        var observed = new AtomicReference<ServerSide>();

        GatewayResult result = authorizeAgainstClosingServer(true, observed);

        assertUnknown(result, "COMMUNICATION_ERROR");
        assertThat(observed.get().requests()).isEqualTo(1);
        assertThat(observed.get().requestLine()).contains("\"requestId\":\"r-1\"");
    }

    @Test
    void inquiryAndCancelConnectFailuresAreUnchanged() throws IOException {
        RestClient client = clientTo(closedPort(), Duration.ofSeconds(2));
        HttpPaymentGateway dead = new HttpPaymentGateway(Map.of("A", client));

        assertThat(dead.inquire(INQUIRY)).isEqualTo(new Failed("COMMUNICATION_ERROR", InquiryFailure.NO_RESPONSE));
        assertThat(dead.inquireCancellation(CANCEL_INQUIRY))
                .isEqualTo(new CancellationInquiryResult.Failed("COMMUNICATION_ERROR", InquiryFailure.NO_RESPONSE));
        assertThat(dead.cancel(CANCEL)).isEqualTo(new CancelResult.Unknown("COMMUNICATION_ERROR"));
    }

    @Test
    void readTimeoutIsUnknown() throws IOException {
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()),
                    Duration.ofMillis(300), Duration.ofMillis(200)));

            assertUnknown(new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST), "RESPONSE_TIMEOUT");
        }
    }

    @Test
    void readTimeoutReasonOnEveryOperation() throws IOException {
        // 연결은 받지만 응답하지 않는 서버
        try (ServerSocket socket = new ServerSocket(0)) {
            HttpPaymentGateway gateway = new HttpPaymentGateway(
                    Map.of("A", clientTo(socket.getLocalPort(), Duration.ofMillis(200))));

            assertThat(gateway.inquire(INQUIRY)).isEqualTo(new Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
            assertThat(gateway.cancel(CANCEL)).isEqualTo(new CancelResult.Unknown("RESPONSE_TIMEOUT"));
            assertThat(gateway.inquireCancellation(CANCEL_INQUIRY))
                    .isEqualTo(new CancellationInquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        }
    }

    @Test
    void connectTimeoutKeepsExistingReason() {
        HttpPaymentGateway gateway = new HttpPaymentGateway(
                Map.of("A", failingClient(new HttpConnectTimeoutException("connect timed out"))));

        assertThat(gateway.authorize(REQUEST))
                .isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
        assertThat(gateway.cancel(CANCEL)).isEqualTo(new CancelResult.Unknown("COMMUNICATION_ERROR"));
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
    void channelIsNotSentToTheProvider() {
        server.expect(requestTo(URL))
                .andExpect(jsonPath("$.channel").doesNotHaveJsonPath())
                .andRespond(json(HttpStatus.OK, "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-000001\"}"));

        gateway.authorize(REQUEST);

        server.verify();
    }

    @Test
    void unconfiguredProviderIsConfigurationBug() {
        AuthorizationRequest other = new AuthorizationRequest("Z", "r-1", Money.won(1000), "t", Instant.parse("2026-12-18T00:00:00Z"),
                Channel.ONLINE);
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
        assertThat(inquire(json(HttpStatus.INTERNAL_SERVER_ERROR, valid)))
                .isEqualTo(new Failed("UNEXPECTED_HTTP_STATUS", InquiryFailure.NO_RESPONSE));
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

    /** 실제 소켓 서버 호출 결과. 서버가 응답 바이트를 flush한 뒤 호출이 끝났는지와 경과 시간을 함께 담는다. */
    private record RawServerCall<T>(T result, long elapsedMillis, boolean flushedBeforeReturn) {}

    /**
     * 요청 헤더를 읽은 뒤 prefix를 그대로 보내고 flush한 다음, 호출이 반환될 때까지(최대 10초) 아무것도 보내지 않고
     * 연결을 유지하는 서버로 운영용 RestClient를 호출한다. 서버 스레드의 예기치 않은 예외는 테스트 스레드로 전달한다.
     */
    private <T> RawServerCall<T> callAgainstRawServer(byte[] responseBytes, Duration readTimeout,
            Function<HttpPaymentGateway, T> call) throws Exception {
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        CountDownLatch flushed = new CountDownLatch(1);
        CountDownLatch callReturned = new CountDownLatch(1);
        AtomicBoolean stopping = new AtomicBoolean();
        ServerSocket socket = new ServerSocket(0);
        Thread serverThread = new Thread(() -> {
            try (Socket client = socket.accept()) {
                InputStream in = client.getInputStream();
                int matched = 0;
                while (matched < 4) {
                    int b = in.read();
                    if (b < 0) {
                        return;
                    }
                    matched = b == (matched % 2 == 0 ? '\r' : '\n') ? matched + 1 : (b == '\r' ? 1 : 0);
                }
                OutputStream out = client.getOutputStream();
                out.write(responseBytes);
                out.flush();
                flushed.countDown();
                callReturned.await(10, TimeUnit.SECONDS);
            } catch (IOException | InterruptedException e) {
                // 클라이언트가 먼저 연결을 끊거나 종료 중 소켓이 닫힌 경우만 의도된 종료다
                if (!stopping.get() && !(e instanceof SocketException)) {
                    serverError.set(e);
                }
            } catch (RuntimeException | Error e) {
                serverError.set(e);
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        try {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()), Duration.ofMillis(300), readTimeout));
            HttpPaymentGateway gateway = new HttpPaymentGateway(Map.of("A", client));
            long start = System.nanoTime();
            T result = assertTimeoutPreemptively(Duration.ofSeconds(15), () -> call.apply(gateway));
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            boolean flushedBefore = flushed.getCount() == 0;
            return new RawServerCall<>(result, elapsed, flushedBefore);
        } finally {
            stopping.set(true);
            callReturned.countDown();
            socket.close();
            serverThread.join(5_000);
            assertThat(serverThread.isAlive()).as("서버 스레드 종료").isFalse();
            assertThat(serverError.get()).as("서버 스레드 예외").isNull();
        }
    }

    private static byte[] httpResponse(int contentLength, byte[] bodyPrefix) {
        byte[] head = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + contentLength
                + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[head.length + bodyPrefix.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(bodyPrefix, 0, all, head.length, bodyPrefix.length);
        return all;
    }

    @Test
    void bodyStallAfterHeadersIsTimedOut() throws Exception {
        byte[] response = httpResponse(1000, "{\"requestId\":".getBytes(StandardCharsets.UTF_8));
        Duration readTimeout = Duration.ofMillis(500);

        RawServerCall<GatewayResult> authorization =
                callAgainstRawServer(response, readTimeout, g -> g.authorize(REQUEST));
        assertThat(authorization.flushedBeforeReturn()).isTrue();
        assertUnknown(authorization.result(), "COMMUNICATION_ERROR");
        // 연결 단계 실패가 아니라 본문 읽기에서 timeout까지 기다렸음을 경과 시간으로 확인한다
        assertThat(authorization.elapsedMillis()).isBetween(400L, 3000L);

        RawServerCall<InquiryResult> inquiry = callAgainstRawServer(response, readTimeout, g -> g.inquire(INQUIRY));
        assertThat(inquiry.flushedBeforeReturn()).isTrue();
        assertThat(inquiry.result()).isEqualTo(new Failed("COMMUNICATION_ERROR", InquiryFailure.NO_RESPONSE));
        assertThat(inquiry.elapsedMillis()).isBetween(400L, 3000L);
    }

    @Test
    void oversizedBodyWithStalledRemainderReturnsPromptly() throws Exception {
        // 선언 길이는 매우 크고 실제로는 상한+1바이트만 보낸 뒤 멈춘다. 남은 본문을 drain하며 기다리면 안 된다
        byte[] response = httpResponse(10_000_000, " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1)
                .getBytes(StandardCharsets.UTF_8));
        Duration readTimeout = Duration.ofSeconds(5);

        RawServerCall<GatewayResult> authorization =
                callAgainstRawServer(response, readTimeout, g -> g.authorize(REQUEST));
        assertThat(authorization.flushedBeforeReturn()).isTrue();
        assertUnknown(authorization.result(), "RESPONSE_TOO_LARGE");
        assertThat(authorization.elapsedMillis()).as("승인 경과(ms)").isLessThan(2000L);

        RawServerCall<InquiryResult> inquiry = callAgainstRawServer(response, readTimeout, g -> g.inquire(INQUIRY));
        assertThat(inquiry.flushedBeforeReturn()).isTrue();
        assertThat(inquiry.result()).isEqualTo(new Failed("RESPONSE_TOO_LARGE"));
        assertThat(inquiry.elapsedMillis()).as("조회 경과(ms)").isLessThan(2000L);
    }

    @Test
    void oversizedBodyTakesPriorityOverStatusAndContentType() {
        String big = " ".repeat(20 * 1024);
        assertUnknown(call(json(HttpStatus.INTERNAL_SERVER_ERROR, big)), "RESPONSE_TOO_LARGE");
        assertUnknown(call(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(big)), "RESPONSE_TOO_LARGE");
        assertThat(inquire(json(HttpStatus.INTERNAL_SERVER_ERROR, big)))
                .isEqualTo(new Failed("RESPONSE_TOO_LARGE", InquiryFailure.NO_RESPONSE));
        assertThat(inquire(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(big)))
                .isEqualTo(new Failed("RESPONSE_TOO_LARGE"));
    }

    @Test
    void unexpectedRuntimeExceptionPropagatesFromAuthorizeAndInquire() {
        RestClient broken = RestClient.builder().baseUrl(BASE_URL)
                .requestInterceptor((req, body, execution) -> {
                    throw new IllegalStateException("버그");
                })
                .build();
        HttpPaymentGateway buggy = new HttpPaymentGateway(Map.of("A", broken));

        assertThatThrownBy(() -> buggy.authorize(REQUEST)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> buggy.inquire(INQUIRY)).isInstanceOf(IllegalStateException.class);
    }

    // ---- 취소·취소 조회 ----

    private static final String CANCEL_URL = BASE_URL + "/v1/cancellations";
    private static final CancellationRequest CANCEL =
            new CancellationRequest("A", "c-1", "A-000001", Money.won(1000), Instant.parse("2026-12-18T00:00:00Z"));
    private static final CancellationInquiryRequest CANCEL_INQUIRY =
            new CancellationInquiryRequest("A", "c-1", "A-000001", Instant.parse("2026-12-18T00:00:00.123456Z"));

    private CancelResult cancel(DefaultResponseCreator response) {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(requestTo(CANCEL_URL)).andRespond(response);
        return new HttpPaymentGateway(Map.of("A", b.build())).cancel(CANCEL);
    }

    private CancelResult cancelJson(String body) {
        return cancel(json(HttpStatus.OK, body));
    }

    private CancellationInquiryResult inquireCancel(DefaultResponseCreator response) {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(method(HttpMethod.GET)).andRespond(response);
        return new HttpPaymentGateway(Map.of("A", b.build())).inquireCancellation(CANCEL_INQUIRY);
    }

    private CancellationInquiryResult inquireCancelJson(String body) {
        return inquireCancel(json(HttpStatus.OK, body));
    }

    @Test
    void cancelCanceledIsParsed() {
        server.expect(requestTo(CANCEL_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.cancelRequestId").value("c-1"))
                .andExpect(jsonPath("$.originalExtTxId").value("A-000001"))
                .andExpect(jsonPath("$.amount").value(1000))
                .andExpect(jsonPath("$.requestedAt").value("2026-12-18T00:00:00Z"))
                .andRespond(json(HttpStatus.OK, "{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\","
                        + "\"cancelExtTxId\":\"AC-1\",\"rejectCode\":null,\"amount\":1000}"));

        assertThat(gateway.cancel(CANCEL)).isEqualTo(new CancelResult.Canceled("AC-1", Money.won(1000)));

        server.verify();
    }

    @Test
    void cancelRejectedRequiresAmount() {
        String head = "{\"cancelRequestId\":\"c-1\",\"status\":\"REJECTED\",\"rejectCode\":\"TEST_REJECT\"";
        assertThat(cancelJson(head + ",\"amount\":1000}"))
                .isEqualTo(new CancelResult.Rejected("TEST_REJECT", Money.won(1000)));
        for (String amount : new String[] {"", ",\"amount\":null", ",\"amount\":0", ",\"amount\":-5",
                ",\"amount\":10.5", ",\"amount\":1000.0", ",\"amount\":\"1000\"", ",\"amount\":true"}) {
            assertThat(cancelJson(head + amount + "}")).as("amount=%s", amount).isInstanceOf(CancelResult.Unknown.class);
        }
        assertThat(cancelJson(head + ",\"amount\":0}")).isEqualTo(new CancelResult.Unknown("INVALID_AMOUNT"));
        assertThat(cancelJson(head + ",\"amount\":\"1000\"}"))
                .isEqualTo(new CancelResult.Unknown("INVALID_FIELD_TYPE"));
    }

    @Test
    void cancelNon200IsUnknown() {
        for (HttpStatus status : new HttpStatus[] {HttpStatus.ACCEPTED, HttpStatus.CONFLICT, HttpStatus.GONE,
                HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.BAD_REQUEST}) {
            assertThat(cancel(json(status, "{\"cancelRequestId\":\"c-1\",\"status\":\"PENDING\"}")))
                    .as("status=%s", status).isEqualTo(new CancelResult.Unknown("UNEXPECTED_HTTP_STATUS"));
        }
    }

    @Test
    void cancelTimeoutIsUnknown() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                    URI.create("http://localhost:" + socket.getLocalPort()),
                    Duration.ofMillis(300), Duration.ofMillis(200)));

            assertThat(new HttpPaymentGateway(Map.of("A", client)).cancel(CANCEL))
                    .isEqualTo(new CancelResult.Unknown("RESPONSE_TIMEOUT"));
        }
    }

    @Test
    void cancelRequestIdMismatchIsUnknown() {
        assertThat(cancelJson("{\"cancelRequestId\":\"c-2\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\",\"amount\":1000}"))
                .isEqualTo(new CancelResult.Unknown("REQUEST_ID_MISMATCH"));
        assertThat(cancelJson("{\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\",\"amount\":1000}"))
                .isEqualTo(new CancelResult.Unknown("REQUEST_ID_MISMATCH"));
    }

    @Test
    void cancelCanceledWithoutExtTxIdIsUnknown() {
        String head = "{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"amount\":1000";
        for (String ext : new String[] {"", ",\"cancelExtTxId\":null", ",\"cancelExtTxId\":\"  \""}) {
            assertThat(cancelJson(head + ext + "}")).as("ext=%s", ext)
                    .isEqualTo(new CancelResult.Unknown("INVALID_EXT_TX_ID"));
        }
        assertThat(cancelJson(head + ",\"cancelExtTxId\":5}"))
                .isEqualTo(new CancelResult.Unknown("INVALID_FIELD_TYPE"));
        assertThat(cancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\"}"))
                .isEqualTo(new CancelResult.Unknown("INVALID_AMOUNT"));
    }

    @Test
    void cancelStrictValidationFailuresAreUnknown() {
        String ok = "{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\",\"amount\":1}";
        assertThat(cancelJson("{\"cancelRequestId\":\"c-1\",\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\"}"))
                .isEqualTo(new CancelResult.Unknown("MALFORMED_BODY"));
        assertThat(cancel(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(ok)))
                .isEqualTo(new CancelResult.Unknown("INVALID_CONTENT_TYPE"));
        assertThat(cancel(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                .body(bytes("{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"A", new int[] {0xC3, 0x28}, "\"}"))))
                .isEqualTo(new CancelResult.Unknown("INVALID_ENCODING"));
        assertThat(cancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"PENDING\"}"))
                .isEqualTo(new CancelResult.Unknown("UNKNOWN_STATUS_VALUE"));
        assertThat(cancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\",\"rejectCode\":\"X\",\"amount\":1}"))
                .isEqualTo(new CancelResult.Unknown("CONFLICTING_RESULT_FIELDS"));
        String tooLarge = ok + " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1 - ok.length());
        assertThat(cancelJson(tooLarge)).isEqualTo(new CancelResult.Unknown("RESPONSE_TOO_LARGE"));
    }

    @Test
    void cancelUnconfiguredProviderIsConfigurationBug() {
        CancellationRequest other = new CancellationRequest("Z", "c-1", "A-1", Money.won(1), Instant.now());
        assertThatThrownBy(() -> gateway.cancel(other)).isInstanceOf(IllegalStateException.class);
        CancellationInquiryRequest otherInquiry = new CancellationInquiryRequest("Z", "c-1", "A-1", Instant.now());
        assertThatThrownBy(() -> gateway.inquireCancellation(otherInquiry)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void inquireCancellationMapsAllStatuses() {
        String head = "{\"cancelRequestId\":\"c-1\",\"status\":\"";
        assertThat(inquireCancelJson(head + "CANCELED\",\"cancelExtTxId\":\"AC-1\",\"amount\":1000}"))
                .isEqualTo(new CancellationInquiryResult.Canceled("AC-1", Money.won(1000)));
        assertThat(inquireCancelJson(head + "REJECTED\",\"rejectCode\":\"TEST_REJECT\",\"amount\":1000}"))
                .isEqualTo(new CancellationInquiryResult.Rejected("TEST_REJECT", Money.won(1000)));
        assertThat(inquireCancelJson(head + "NOT_FOUND\",\"amount\":null,\"cancelExtTxId\":null,\"rejectCode\":null}"))
                .isEqualTo(new CancellationInquiryResult.NotFound());
        assertThat(inquireCancelJson(head + "NOT_FOUND_FINAL\"}"))
                .isEqualTo(new CancellationInquiryResult.NotFoundFinal());
        assertThat(inquireCancelJson(head + "PENDING\"}")).isEqualTo(new CancellationInquiryResult.Pending());
        assertThat(inquireCancelJson(head + "CONFLICT\"}")).isEqualTo(new CancellationInquiryResult.Conflict());
    }

    @Test
    void inquireCancellationSendsRequestedAtAndOriginalExtTxId() {
        RestClient.Builder b = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer s = MockRestServiceServer.bindTo(b).build();
        s.expect(method(HttpMethod.GET))
                .andExpect(requestTo(org.hamcrest.Matchers.startsWith(CANCEL_URL + "/c-1?")))
                .andExpect(r -> assertThat(java.net.URLDecoder.decode(r.getURI().getRawQuery(), StandardCharsets.UTF_8))
                        .isEqualTo("requestedAt=2026-12-18T00:00:00.123456Z&originalExtTxId=A-000001"))
                .andRespond(json(HttpStatus.OK, "{\"cancelRequestId\":\"c-1\",\"status\":\"NOT_FOUND\"}"));

        assertThat(new HttpPaymentGateway(Map.of("A", b.build())).inquireCancellation(CANCEL_INQUIRY))
                .isEqualTo(new CancellationInquiryResult.NotFound());

        s.verify();
    }

    @Test
    void inquireCancellationValidationFailuresAreFailed() throws Exception {
        String ok = "{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"AC-1\",\"amount\":1}";
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"NOT_FOUND\",\"status\":\"NOT_FOUND\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("MALFORMED_BODY"));
        assertThat(inquireCancel(withStatus(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body(ok)))
                .isEqualTo(new CancellationInquiryResult.Failed("INVALID_CONTENT_TYPE"));
        assertThat(inquireCancel(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                .body(bytes("{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"A", new int[] {0xFF}, "\"}"))))
                .isEqualTo(new CancellationInquiryResult.Failed("INVALID_ENCODING"));
        String tooLarge = ok + " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1 - ok.length());
        assertThat(inquireCancelJson(tooLarge)).isEqualTo(new CancellationInquiryResult.Failed("RESPONSE_TOO_LARGE"));
        assertThat(inquireCancel(json(HttpStatus.BAD_REQUEST, "{}")))
                .isEqualTo(new CancellationInquiryResult.Failed("UNEXPECTED_HTTP_STATUS"));
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-2\",\"status\":\"NOT_FOUND\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("REQUEST_ID_MISMATCH"));
        // 필수 필드 누락·타입 오류는 Failed
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"amount\":1}"))
                .isEqualTo(new CancellationInquiryResult.Failed("INVALID_EXT_TX_ID"));
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"REJECTED\",\"rejectCode\":\"X\",\"amount\":\"1\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("INVALID_FIELD_TYPE"));
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"REJECTED\",\"rejectCode\":\"X\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("INVALID_AMOUNT"));
        // 2a 조회와 같은 규칙: 비확정 상태에 확정 근거 필드가 있으면 충돌이다
        for (String status : new String[] {"NOT_FOUND", "NOT_FOUND_FINAL", "PENDING", "CONFLICT"}) {
            assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"" + status + "\",\"amount\":1}"))
                    .as(status).isEqualTo(new CancellationInquiryResult.Failed("CONFLICTING_RESULT_FIELDS"));
        }
        // 본문 정지
        byte[] stalled = httpResponse(1000, "{\"cancelRequestId\":".getBytes(StandardCharsets.UTF_8));
        RawServerCall<CancellationInquiryResult> call =
                callAgainstRawServer(stalled, Duration.ofMillis(500), g -> g.inquireCancellation(CANCEL_INQUIRY));
        assertThat(call.result())
                .isEqualTo(new CancellationInquiryResult.Failed("COMMUNICATION_ERROR", InquiryFailure.NO_RESPONSE));
    }

    @Test
    void unknownStatusIsFailed() {
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\",\"status\":\"WHATEVER\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("UNKNOWN_STATUS_VALUE"));
        assertThat(inquireCancelJson("{\"cancelRequestId\":\"c-1\"}"))
                .isEqualTo(new CancellationInquiryResult.Failed("UNKNOWN_STATUS_VALUE"));
    }

    // ---- 조회 실패의 종류 ----

    private void assertBothInquiriesFail(DefaultResponseCreator authorization, DefaultResponseCreator cancellation,
            String reason, InquiryFailure kind) {
        assertThat(inquire(authorization)).isEqualTo(new Failed(reason, kind));
        assertThat(inquireCancel(cancellation)).isEqualTo(new CancellationInquiryResult.Failed(reason, kind));
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503})
    void serverErrorMeansNoResponse(int status) {
        DefaultResponseCreator response = json(HttpStatus.valueOf(status), "{}");

        assertBothInquiriesFail(response, response, "UNEXPECTED_HTTP_STATUS", InquiryFailure.NO_RESPONSE);
    }

    @Test
    void oversizedServerErrorKeepsReasonAndMeansNoResponse() {
        DefaultResponseCreator response = json(HttpStatus.SERVICE_UNAVAILABLE,
                " ".repeat(HttpPaymentGateway.MAX_RESPONSE_BYTES + 1));

        assertBothInquiriesFail(response, response, "RESPONSE_TOO_LARGE", InquiryFailure.NO_RESPONSE);
    }

    @ParameterizedTest
    @ValueSource(ints = {202, 302, 400, 404, 409, 410})
    void otherStatusIsUntrusted(int status) {
        DefaultResponseCreator response = json(HttpStatus.valueOf(status), "{}");

        assertBothInquiriesFail(response, response, "UNEXPECTED_HTTP_STATUS", InquiryFailure.UNTRUSTED);
    }

    @Test
    void brokenBodyIsUntrusted() {
        DefaultResponseCreator response = json(HttpStatus.OK, "not-json");

        assertBothInquiriesFail(response, response, "MALFORMED_BODY", InquiryFailure.UNTRUSTED);
    }

    // ---- 취소 응답 경계값과 금액 전달 계약(외부 리뷰 L-2) ----

    private static String rejectedBody(String rejectCodePart, String amountPart, String extra) {
        return "{\"cancelRequestId\":\"c-1\",\"status\":\"REJECTED\"" + rejectCodePart + amountPart + extra + "}";
    }

    private static String canceledBody(String extTxId, String amountPart) {
        return "{\"cancelRequestId\":\"c-1\",\"status\":\"CANCELED\",\"cancelExtTxId\":\"" + extTxId + "\"" + amountPart + "}";
    }

    private void assertBothFail(String body, String reason) {
        assertThat(cancelJson(body)).as("POST body=%s", body).isEqualTo(new CancelResult.Unknown(reason));
        assertThat(inquireCancelJson(body)).as("GET body=%s", body).isEqualTo(new CancellationInquiryResult.Failed(reason));
    }

    @Test
    void rejectedWithoutValidRejectCodeIsInvalidDeclineCode() {
        for (String rejectCode : new String[] {"", ",\"rejectCode\":null", ",\"rejectCode\":\"  \""}) {
            assertBothFail(rejectedBody(rejectCode, ",\"amount\":1000", ""), "INVALID_DECLINE_CODE");
        }
    }

    @Test
    void cancelExtTxIdLengthBoundaryIs64() {
        String id64 = "C".repeat(64);
        assertThat(cancelJson(canceledBody(id64, ",\"amount\":1000")))
                .isEqualTo(new CancelResult.Canceled(id64, Money.won(1000)));
        assertThat(inquireCancelJson(canceledBody(id64, ",\"amount\":1000")))
                .isEqualTo(new CancellationInquiryResult.Canceled(id64, Money.won(1000)));
        assertBothFail(canceledBody("C".repeat(65), ",\"amount\":1000"), "INVALID_EXT_TX_ID");
    }

    @Test
    void amountBeyondLongRangeIsInvalidAmount() {
        assertBothFail(canceledBody("AC-1", ",\"amount\":9223372036854775808"), "INVALID_AMOUNT");
        assertBothFail(rejectedBody(",\"rejectCode\":\"X\"", ",\"amount\":9223372036854775808", ""), "INVALID_AMOUNT");
    }

    @Test
    void rejectedWithCancelExtTxIdIsConflictingFields() {
        assertBothFail(rejectedBody(",\"rejectCode\":\"X\"", ",\"amount\":1000", ",\"cancelExtTxId\":\"AC-1\""),
                "CONFLICTING_RESULT_FIELDS");
    }

    @Test
    void adapterPassesResponseAmountThroughWithoutComparingToRequest() {
        // 요청 1000원(CANCEL), 응답 900원: 금액 대조는 반영 계층 책임이다
        assertThat(cancelJson(canceledBody("AC-1", ",\"amount\":900")))
                .isEqualTo(new CancelResult.Canceled("AC-1", Money.won(900)));
        assertThat(cancelJson(rejectedBody(",\"rejectCode\":\"X\"", ",\"amount\":900", "")))
                .isEqualTo(new CancelResult.Rejected("X", Money.won(900)));
        assertThat(inquireCancelJson(canceledBody("AC-1", ",\"amount\":900")))
                .isEqualTo(new CancellationInquiryResult.Canceled("AC-1", Money.won(900)));
        assertThat(inquireCancelJson(rejectedBody(",\"rejectCode\":\"X\"", ",\"amount\":900", "")))
                .isEqualTo(new CancellationInquiryResult.Rejected("X", Money.won(900)));
    }
}

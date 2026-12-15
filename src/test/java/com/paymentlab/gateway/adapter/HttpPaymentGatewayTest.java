package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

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
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpPaymentGatewayTest {

    private static final String BASE_URL = "http://pg-a.test";
    private static final AuthorizationRequest REQUEST =
            new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1");

    private final RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final HttpPaymentGateway gateway = new HttpPaymentGateway(Map.of("A", builder.build()));

    private void respond(HttpStatus status, String body) {
        server.expect(requestTo(BASE_URL + "/v1/authorizations"))
                .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    private void respondOk(String body) {
        respond(HttpStatus.OK, body);
    }

    @Test
    void approvedBodyBecomesApproved() {
        respondOk("{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-000001\"}");

        assertThat(gateway.authorize(REQUEST)).isEqualTo(new Approved("A-000001"));
    }

    @Test
    void declinedBodyBecomesDeclined() {
        respondOk("{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"CARD_DECLINED\"}");

        assertThat(gateway.authorize(REQUEST)).isEqualTo(new Declined("CARD_DECLINED"));
    }

    @Test
    void invalidResponseIsUnknown() {
        String id65 = "A".repeat(65);
        String[] bodies = {
            "",
            "{\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}",
            "{\"requestId\":\"other\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}",
            "{\"requestId\":\"r-1\",\"status\":\"APPROVED\"}",
            "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":null}",
            "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"   \"}",
            "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"" + id65 + "\"}",
            "{\"requestId\":\"r-1\",\"status\":\"DECLINED\"}",
            "{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\" \"}",
        };
        for (String body : bodies) {
            MockRestServiceServer s = MockRestServiceServer.bindTo(builder).build();
            s.expect(requestTo(BASE_URL + "/v1/authorizations"))
                    .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
            GatewayResult result = new HttpPaymentGateway(Map.of("A", builder.build())).authorize(REQUEST);
            assertThat(result).as("body=%s", body).isInstanceOf(Unknown.class);
            assertThat(((Unknown) result).reason()).isNotBlank();
        }
    }

    @Test
    void invalidStatusCodeIsUnknown() {
        // 200이 아닌 성공/리다이렉트 상태는 본문이 유효해도 판정하지 않는다
        String valid = "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-1\"}";
        for (HttpStatus status : new HttpStatus[] {HttpStatus.FOUND, HttpStatus.MOVED_PERMANENTLY,
                HttpStatus.CREATED, HttpStatus.ACCEPTED}) {
            MockRestServiceServer s = MockRestServiceServer.bindTo(builder).build();
            s.expect(requestTo(BASE_URL + "/v1/authorizations"))
                    .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(valid));
            GatewayResult result = new HttpPaymentGateway(Map.of("A", builder.build())).authorize(REQUEST);
            assertThat(result).as("status=%s", status).isInstanceOf(Unknown.class);
        }
    }

    @Test
    void serverErrorIsUnknown() {
        respond(HttpStatus.INTERNAL_SERVER_ERROR, "{\"requestId\":\"r-1\",\"status\":\"DECLINED\",\"declineCode\":\"X\"}");

        assertThat(gateway.authorize(REQUEST)).isInstanceOf(Unknown.class);
    }

    @Test
    void clientErrorIsUnknown() {
        for (HttpStatus status : new HttpStatus[] {HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT}) {
            MockRestServiceServer s = MockRestServiceServer.bindTo(builder).build();
            s.expect(requestTo(BASE_URL + "/v1/authorizations"))
                    .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body("{}"));
            GatewayResult result = new HttpPaymentGateway(Map.of("A", builder.build())).authorize(REQUEST);
            assertThat(result).as("status=%s", status).isInstanceOf(Unknown.class);
        }
    }

    @Test
    void unparseableBodyIsUnknown() {
        respondOk("not-json");
        assertThat(gateway.authorize(REQUEST)).isInstanceOf(Unknown.class);

        MockRestServiceServer s = MockRestServiceServer.bindTo(builder).build();
        s.expect(requestTo(BASE_URL + "/v1/authorizations"))
                .andRespond(withSuccess("{\"requestId\":\"r-1\",\"status\":\"WEIRD\"}", MediaType.APPLICATION_JSON));
        assertThat(new HttpPaymentGateway(Map.of("A", builder.build())).authorize(REQUEST))
                .isInstanceOf(Unknown.class);
    }

    @Test
    void connectionRefusedIsUnknown() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RestClient client = GatewayConfig.restClient(new GatewayProperties.Provider(
                URI.create("http://localhost:" + closedPort), Duration.ofMillis(300), Duration.ofSeconds(2)));

        GatewayResult result = new HttpPaymentGateway(Map.of("A", client)).authorize(REQUEST);

        assertThat(result).isInstanceOf(Unknown.class);
    }

    @Test
    void sendsRequestIdAmountAndToken() {
        server.expect(requestTo(BASE_URL + "/v1/authorizations"))
                .andExpect(method(org.springframework.http.HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.requestId").value("r-1"))
                .andExpect(jsonPath("$.amount").value(1000))
                .andExpect(jsonPath("$.authToken").value("mock-token-1"))
                .andRespond(withSuccess(
                        "{\"requestId\":\"r-1\",\"status\":\"APPROVED\",\"extTxId\":\"A-000001\"}",
                        MediaType.APPLICATION_JSON));

        gateway.authorize(REQUEST);

        server.verify();
    }

    @Test
    void unconfiguredProviderIsConfigurationBug() {
        AuthorizationRequest other = new AuthorizationRequest("Z", "r-1", Money.won(1000), "t");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.authorize(other))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void gatewayRequestToStringMasksAuthToken() {
        String text = new HttpPaymentGateway.GatewayRequest("r-1", 1000, "mock-token-1").toString();

        assertThat(text).doesNotContain("mock-token-1").contains("****").contains("r-1").contains("1000");
    }
}

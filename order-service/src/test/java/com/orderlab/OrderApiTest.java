package com.orderlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.orderlab.support.OrderIntegrationTest;
import com.orderlab.web.TokenInterceptor;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class OrderApiTest extends OrderIntegrationTest {

    @Test
    void rejectsLooseJson() throws Exception {
        String hundredOne = IntStream.range(0, 101)
                .mapToObj(i -> "{\"itemRef\":\"i%d\",\"listAmount\":1,\"productDiscount\":0}".formatted(i))
                .collect(Collectors.joining(","));
        for (String body : new String[] {
                SAMPLE.replace("\"memberId\":1", "\"memberId\":1,\"extra\":1"),
                SAMPLE.replace("85000", "85000.5"),
                SAMPLE.replace("85000", "\"85000\""),
                SAMPLE.replace("\"memberId\":1", "\"memberId\":1,\"memberId\":1"),
                "{\"memberId\":1,\"amount\":101,\"couponDiscount\":0,\"items\":[" + hundredOne + "]}",
                SAMPLE + " ".repeat(200_000)}) {
            Response response = putOrder("O-1", body);

            assertThat(response.status()).isEqualTo(400);
            assertThat(response.code()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(countOrders()).isZero();
        assertThat(registrations()).isEmpty();
    }

    @Test
    void rejectsMismatchedAmountWith422() throws Exception {
        Response response = putOrder("O-1", SAMPLE.replace("85000", "85001"));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.code()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsInvalidPathAndContentType() throws Exception {
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                put("/v1/orders/online/O-1").contentType(MediaType.APPLICATION_JSON).content(SAMPLE),
                put("/v1/orders/WEB/O-1").contentType(MediaType.APPLICATION_JSON).content(SAMPLE),
                put("/v1/orders/ONLINE/{ref}", "a".repeat(65)).contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE),
                put("/v1/orders/ONLINE/{ref}", "주문1").contentType(MediaType.APPLICATION_JSON).content(SAMPLE),
                put("/v1/orders/ONLINE/O-1").contentType(MediaType.TEXT_PLAIN).content(SAMPLE),
                put("/v1/orders/ONLINE/O-1").content(SAMPLE),
                get("/v1/orders/WEB/O-1")}) {
            Response response = perform(request.header("X-Client-Token", CLIENT_TOKEN));

            assertThat(response.status()).isEqualTo(400);
            assertThat(response.code()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void unknownOrderIs404() throws Exception {
        Response response = getOrder("none");

        assertThat(response.status()).isEqualTo(404);
        assertThat(response.code()).isEqualTo("ORDER_NOT_FOUND");
    }

    @Test
    void tokens() throws Exception {
        putOrder("O-1", SAMPLE);
        int calls = registrations().size();
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                get("/v1/orders/ONLINE/O-1"),
                get("/v1/orders/ONLINE/O-1").header("X-Client-Token", "wrong"),
                get("/v1/orders/ONLINE/O-1").header("X-Client-Token", CLIENT_TOKEN + " "),
                get("/v1/orders/ONLINE/O-1").header("X-Client-Token", CLIENT_TOKEN, CLIENT_TOKEN),
                get("/v1/orders/ONLINE/O-1").header("X-Client-Token", EVENT_TOKEN),
                get("/v1/orders/ONLINE/O-1").header("X-Service-Token", EVENT_TOKEN),
                get("/v1/orders/none").header("X-Client-Token", "wrong"),
                put("/v1/orders/ONLINE/O-2").contentType(MediaType.APPLICATION_JSON).content(SAMPLE),
                post("/v1/payment-events"),
                post("/v1/payment-events").header("X-Service-Token", CLIENT_TOKEN),
                post("/v1/payment-events").header("X-Client-Token", CLIENT_TOKEN),
                post("/v1/payment-events").header("X-Service-Token", EVENT_TOKEN, EVENT_TOKEN)}) {
            Response response = perform(request);

            assertThat(response.status()).isEqualTo(401);
            assertThat(response.code()).isEqualTo("UNAUTHENTICATED");
        }
        assertThat(countOrders()).isEqualTo(1);
        assertThat(registrations()).hasSize(calls);
        // 본문이 없어 400이다. 여기서는 인증을 지났는지만 본다
        assertThat(perform(post("/v1/payment-events").header("X-Service-Token", EVENT_TOKEN)).status())
                .isNotEqualTo(401);
    }

    @Test
    void emptyConfiguredTokenRejectsEverything() {
        for (String configured : new String[] {"", "  ", null}) {
            TokenInterceptor interceptor = new TokenInterceptor("X-Client-Token", configured, jsonMapper);
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Client-Token", configured == null ? "" : configured);
            MockHttpServletResponse response = new MockHttpServletResponse();

            assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
        }
    }
}

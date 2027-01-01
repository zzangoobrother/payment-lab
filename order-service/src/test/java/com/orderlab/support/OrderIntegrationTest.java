package com.orderlab.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 서비스 테스트의 공용 기반 클래스.
 * MySQL 컨테이너와 결제 등록 API를 흉내 내는 HTTP 서버는 JVM당 한 번만 띄운다.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class OrderIntegrationTest {

    protected static final String CLIENT_TOKEN = "test-client-token";
    protected static final String EVENT_TOKEN = "test-event-token";
    protected static final String REGISTRATION_TOKEN = "test-registration-token";

    private static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7");
    private static final HttpServer PAYMENT;
    private static final List<Registration> REGISTRATIONS = new CopyOnWriteArrayList<>();
    private static volatile Responder responder;

    /** 결제가 받은 등록 요청 하나. */
    public record Registration(String method, String path, List<String> serviceTokens, String body) {
    }

    /** 등록 요청의 응답 코드를 정한다. 붙들어 두려면 안에서 기다린다. */
    @FunctionalInterface
    public interface Responder {
        int statusFor(Registration registration) throws Exception;
    }

    static {
        MYSQL.start();
        try {
            PAYMENT = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        PAYMENT.createContext("/", exchange -> {
            Registration registration = new Registration(exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(), exchange.getRequestHeaders().get("X-Service-Token"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            REGISTRATIONS.add(registration);
            try {
                exchange.sendResponseHeaders(responder.statusFor(registration), -1);
            } catch (Exception e) {
                // 호출자가 기다리다 끊은 경우
            } finally {
                exchange.close();
            }
        });
        PAYMENT.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "fake-payment");
            thread.setDaemon(true);
            return thread;
        }));
        PAYMENT.start();
    }

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected JsonMapper jsonMapper;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("order.client-token", () -> CLIENT_TOKEN);
        registry.add("order.payment-event-token", () -> EVENT_TOKEN);
        registry.add("payment.order-registration-token", () -> REGISTRATION_TOKEN);
        // 주소 끝의 "/"는 있어도 된다
        registry.add("payment.base-url", () -> "http://localhost:" + PAYMENT.getAddress().getPort() + "/");
    }

    @BeforeEach
    void resetState() {
        jdbc.update("DELETE FROM inbox_event");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        REGISTRATIONS.clear();
        responder = registration -> 201;
    }

    @AfterEach
    void resetResponder() {
        responder = registration -> 201;
    }

    protected static void respondWith(Responder next) {
        responder = next;
    }

    protected static List<Registration> registrations() {
        return List.copyOf(REGISTRATIONS);
    }

    protected static Connection newConnection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    /** 응답 코드와 본문. */
    public record Response(int status, JsonNode body) {
        public String code() {
            return body.path("code").asString();
        }
    }

    protected Response putOrder(String orderRef, String body) throws Exception {
        return perform(MockMvcRequestBuilders.put("/v1/orders/ONLINE/{orderRef}", orderRef)
                .header("X-Client-Token", CLIENT_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8)));
    }

    protected Response getOrder(String orderRef) throws Exception {
        return perform(MockMvcRequestBuilders.get("/v1/orders/ONLINE/{orderRef}", orderRef)
                .header("X-Client-Token", CLIENT_TOKEN));
    }

    protected Response perform(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        var response = mockMvc.perform(request).andReturn().getResponse();
        byte[] content = response.getContentAsByteArray();
        return new Response(response.getStatus(),
                content.length == 0 ? jsonMapper.createObjectNode() : jsonMapper.readTree(content));
    }

    protected long countOrders() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM orders", Long.class);
    }

    /** 설계 5.2의 예시 본문. */
    protected static final String SAMPLE = """
            {"memberId":1,"amount":85000,"couponDiscount":5000,
             "items":[{"itemRef":"A","listAmount":60000,"productDiscount":6000},
                      {"itemRef":"B","listAmount":40000,"productDiscount":4000}]}""";
}

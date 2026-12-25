package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 1 인수 테스트(T01, T02). 실제 HTTP 서버에 JDK HttpClient로 동시 요청을 보내
 * 멱등 키 재요청과 같은 주문 중복 결제가 차단되는지 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentConcurrencyAcceptanceTest extends IntegrationTest {

    private static final int CONCURRENCY = 20;
    private static final long TIMEOUT_SECONDS = 30;
    private static final String ORDER_REF = "O-7001";

    /** 본문은 한 번만 파싱한다. 필요한 필드를 읽을 때 누락이나 타입 불일치는 테스트 실패로 드러난다. */
    record Reply(int status, String body, JsonNode json) {
        /** 최상위 paymentId. 양의 정수가 아니면 실패한다. */
        Long paymentId() {
            JsonNode node = json.get("paymentId");
            assertThat(node).as("최상위 paymentId 존재: %s", body).isNotNull();
            assertThat(node.isIntegralNumber() && node.canConvertToLong())
                    .as("paymentId는 정수여야 함: %s", body).isTrue();
            assertThat(node.longValue()).as("paymentId는 양수여야 함: %s", body).isPositive();
            return node.longValue();
        }

        /** 최상위 결제 상태. 문자열이 아니면 실패한다. */
        String paymentStatus() {
            JsonNode node = json.get("status");
            assertThat(node).as("최상위 status 존재: %s", body).isNotNull();
            assertThat(node.isString()).as("status는 문자열이어야 함: %s", body).isTrue();
            return node.stringValue();
        }

        /** 오류 코드. 오류 응답에서만 호출한다. */
        String code() {
            JsonNode node = json.get("code");
            assertThat(node).as("최상위 code 존재: %s", body).isNotNull();
            assertThat(node.isString()).as("code는 문자열이어야 함: %s", body).isTrue();
            return node.stringValue();
        }
    }

    /**
     * 최초 멱등 조회가 빈 결과를 돌려준 직후 지정한 수만큼의 요청을 배리어에서 합류시키는 테스트용 장치.
     * 리포지토리가 인터페이스 프록시라 Mockito spy의 callRealMethod를 쓸 수 없어 AOP 프록시로 감싼다.
     */
    static class LookupGate {
        private volatile CyclicBarrier barrier;
        private final AtomicInteger passed = new AtomicInteger();

        int passedCount() {
            return passed.get();
        }

        void arm(int parties) {
            passed.set(0);
            barrier = new CyclicBarrier(parties);
        }

        void disarm() {
            barrier = null;
        }

        void awaitIfArmed() throws Exception {
            CyclicBarrier current = barrier;
            if (current != null) {
                current.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                passed.incrementAndGet();
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class GateConfig {

        @Bean
        LookupGate lookupGate() {
            return new LookupGate();
        }

        @Bean
        static BeanPostProcessor idempotencyLookupGateInstaller(ObjectProvider<LookupGate> gate) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof IdempotencyRequestRepository)) {
                        return bean;
                    }
                    ProxyFactory factory = new ProxyFactory(bean);
                    factory.setProxyTargetClass(false);
                    factory.addAdvice((MethodInterceptor) invocation -> {
                        Object result = invocation.proceed();
                        if (invocation.getMethod().getName().equals("findByClientScopeAndOperationAndIdemKey")
                                && result instanceof Optional<?> found && found.isEmpty()) {
                            gate.getObject().awaitIfArmed();
                        }
                        return result;
                    });
                    return factory.getProxy();
                }
            };
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    LookupGate lookupGate;

    @Autowired
    JsonMapper jsonMapper;

    @MockitoSpyBean
    PaymentGateway gateway;

    private HttpClient client;
    private ExecutorService executor;

    @BeforeEach
    void setUpClient() {
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build();
        executor = Executors.newFixedThreadPool(CONCURRENCY + 2);
    }

    @AfterEach
    void tearDownExecutor() {
        executor.shutdownNow();
    }

    private static String body(String orderRef, long amount, String token) {
        return "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[{\"method\":\"CARD\","
                + "\"amount\":" + amount + "}],\"authToken\":\"" + token + "\"}";
    }

    private Reply post(String key, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments"))
                .headers(TestCallers.headers(TestCallers.MEMBER))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body(), jsonMapper.readTree(response.body()));
    }

    /** 모든 작업이 준비된 뒤 하나의 래치로 동시에 출발시키고, 제한 시간 안에 결과를 모은다. */
    private List<Reply> fireConcurrently(List<Callable<Reply>> tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Reply>> futures = new ArrayList<>();
        for (Callable<Reply> task : tasks) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("출발 신호를 받지 못했습니다");
                }
                return task.call();
            }));
        }
        assertThat(ready.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("모든 스레드 준비").isTrue();
        start.countDown();
        List<Reply> replies = new ArrayList<>();
        for (Future<Reply> future : futures) {
            replies.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
        return replies;
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    /** 주문 행이 없으면 실패하고, active_payment_id가 SQL NULL이면 null을 돌려준다. */
    private Long activePaymentId(String orderRef) {
        List<Long> values = jdbcTemplate.query(
                "SELECT active_payment_id FROM orders WHERE channel = ? AND order_ref = ?",
                (rs, n) -> rs.getObject(1, Long.class), Channel.ONLINE.name(), orderRef);
        assertThat(values).as("주문 행 %s", orderRef).hasSize(1);
        return values.getFirst();
    }

    private long countStatus(List<Reply> replies, int status) {
        return replies.stream().filter(r -> r.status() == status).count();
    }

    @Test
    void t01_sameKeyConcurrent20Requests() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        String json = body(ORDER_REF, 80000, "mock-approve");
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) {
            tasks.add(() -> post("t01-key", json));
        }

        List<Reply> replies = fireConcurrently(tasks);

        assertThat(countStatus(replies, 201)).as("201 응답 수: %s", replies).isEqualTo(1);
        assertThat(replies).allSatisfy(r -> assertThat(r.status()).isIn(200, 201, 202));
        assertThat(replies.stream().map(Reply::paymentId).distinct().toList()).hasSize(1).doesNotContainNull();
        assertThat(count("payment")).isEqualTo(1);
        assertThat(count("payment_entry")).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
    }

    @Test
    void t01_sameKeyDifferentPayloadIs409() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        Reply first = post("t01-key", body(ORDER_REF, 80000, "mock-approve"));
        Reply second = post("t01-key", body(ORDER_REF, 70000, "mock-approve"));

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(count("payment")).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentOrdersRace() throws Exception {
        testOrders.create("O-7101", Channel.ONLINE, 80000);
        testOrders.create("O-7102", Channel.ONLINE, 80000);

        // 두 TX가 최초 멱등 조회에서 모두 빈 결과를 얻은 직후 배리어에서 합류시킨다
        lookupGate.arm(2);

        List<String> orderRefs = List.of("O-7101", "O-7102");
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (String orderRef : orderRefs) {
            tasks.add(() -> post("race-key", body(orderRef, 80000, "mock-approve")));
        }
        List<Reply> replies;
        try {
            replies = fireConcurrently(tasks);
        } finally {
            lookupGate.disarm();
        }

        // 유일 키 충돌 뒤 재조회가 빈 결과였다면 세 번째 배리어 대기가 시간 초과됐을 것이므로, passedCount == 2는 패자의 재조회가 커밋된 행을 읽었다는 증명이다
        // 두 요청이 모두 빈 조회 뒤 배리어를 통과했으므로, 패자는 실제 유일 키 충돌 경로로 409를 받은 것이다
        assertThat(lookupGate.passedCount()).isEqualTo(2);
        assertThat(countStatus(replies, 201)).as("응답: %s", replies).isEqualTo(1);
        assertThat(countStatus(replies, 409)).as("응답: %s", replies).isEqualTo(1);

        // fireConcurrently는 제출 순서대로 결과를 돌려주므로 같은 인덱스가 같은 요청이다
        int winnerIndex = replies.get(0).status() == 201 ? 0 : 1;
        Reply winner = replies.get(winnerIndex);
        Reply loser = replies.get(1 - winnerIndex);
        String winnerOrderRef = orderRefs.get(winnerIndex);
        String loserOrderRef = orderRefs.get(1 - winnerIndex);
        assertThat(loser.status()).isEqualTo(409);
        assertThat(loser.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        Long winnerId = winner.paymentId();

        assertThat(count("payment")).isEqualTo(1);
        assertThat(count("payment_entry")).isEqualTo(1);
        assertThat(count("payment_attempt")).isEqualTo(1);
        assertThat(count("idempotency_request")).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(activePaymentId(winnerOrderRef)).as("승자 주문의 active_payment_id").isEqualTo(winnerId);
        assertThat(activePaymentId(loserOrderRef)).as("패자 주문의 active_payment_id").isNull();
        String paymentOrderRef = jdbcTemplate.queryForObject(
                "SELECT order_ref FROM payment WHERE id = ?", String.class, winnerId);
        assertThat(paymentOrderRef).isEqualTo(winnerOrderRef);
    }

    @Test
    void replayAndConflictDuringAuthorization() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        CountDownLatch inGateway = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            inGateway.countDown();
            if (!release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("게이트웨이 정지 해제 시간 초과");
            }
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());

        String json = body(ORDER_REF, 80000, "mock-approve");
        Future<Reply> original = executor.submit(() -> post("slow-key", json));
        try {
            assertThat(inGateway.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("게이트웨이 호출 진입").isTrue();

            Reply replay = post("slow-key", json);
            Reply other = post("other-key", json);

            assertThat(replay.status()).isEqualTo(202);
            assertThat(replay.paymentStatus()).isEqualTo("PROCESSING");
            assertThat(other.status()).isEqualTo(409);
            assertThat(other.code()).isEqualTo("ORDER_ALREADY_HAS_ACTIVE_PAYMENT");
            Long processingId = replay.paymentId();
            assertThat(processingId).isPositive();

            release.countDown();
            Reply done = original.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(done.status()).isEqualTo(201);
            assertThat(done.paymentStatus()).isEqualTo("PAID");
            assertThat(done.paymentId()).isEqualTo(processingId);
        } finally {
            release.countDown();
            original.cancel(true);
        }
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(count("payment")).isEqualTo(1);
    }

    @Test
    void t02_sameOrderDifferentKeysConcurrent20Requests() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        String json = body(ORDER_REF, 80000, "mock-approve");
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) {
            String key = "t02-key-" + i;
            tasks.add(() -> post(key, json));
        }

        List<Reply> replies = fireConcurrently(tasks);

        assertThat(countStatus(replies, 201)).as("응답: %s", replies).isEqualTo(1);
        List<Reply> conflicts = replies.stream().filter(r -> r.status() == 409).toList();
        assertThat(conflicts).hasSize(CONCURRENCY - 1);
        assertThat(conflicts).allSatisfy(r -> assertThat(r.code()).isEqualTo("ORDER_ALREADY_HAS_ACTIVE_PAYMENT"));
        assertThat(count("payment")).isEqualTo(1);
        assertThat(count("payment_leg")).isEqualTo(1);
        assertThat(count("payment_attempt")).isEqualTo(1);
        assertThat(count("payment_entry")).isEqualTo(1);
        assertThat(count("idempotency_request")).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
    }
}

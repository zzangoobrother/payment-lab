package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.application.OutboxSender.RunResult;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.support.FakeOrderService;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.MutableClock;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 전송 한 바퀴(Phase 6c 설계 5.6). 배경 전송은 끄고 runOnce를 직접 부른다. O 번호는 설계 6.1의 검증 표다. */
@TestPropertySource(properties = {"payment.outbox.order-service-token=test-event-token",
        "payment.outbox.sender-enabled=false"})
@ExtendWith(OutputCaptureExtension.class)
class OutboxSenderTest extends OutboxScenarios {

    private static final FakeOrderService ORDER_SERVICE = new FakeOrderService();
    private static final Pattern PAYLOAD_KEY = Pattern.compile("\"paymentId\":(\\d+),\"sequence\":(\\d+)");

    @DynamicPropertySource
    static void orderService(DynamicPropertyRegistry registry) {
        registry.add("payment.outbox.order-service-url", ORDER_SERVICE::url);
    }

    @AfterAll
    static void closeOrderService() {
        ORDER_SERVICE.close();
    }

    @Autowired
    OutboxSender sender;
    @Autowired
    MeterRegistry registry;
    @Autowired
    DataSource dataSource;
    @MockitoSpyBean
    OutboxStore store;
    @Autowired
    OutboxProperties properties;

    @BeforeEach
    void resetOrderService() {
        ORDER_SERVICE.reset();
    }

    /** 연결과 읽기 제한만 바꾼 전송기. 선점 기한은 설정 검증(묶음의 최대 전송 시간보다 길어야 한다)에 맞춘다. */
    private OutboxSender senderWithTimeout(Duration timeout) {
        OutboxProperties slow = new OutboxProperties(properties.orderServiceUrl(), properties.orderServiceToken(),
                timeout, timeout, properties.senders(), properties.batchSize(), properties.pollInterval(),
                timeout.multipliedBy(2L * properties.batchSize() + 1), properties.pauseOnFailure(), false);
        return new OutboxSender(store, new OrderEventClient(slow), slow, testTime.clock(), registry);
    }

    /** 받은 요청을 "결제:순번"으로 읽는다. */
    private static List<String> receivedKeys() {
        return ORDER_SERVICE.received().stream().map(request -> key(request.body())).toList();
    }

    private static String key(String body) {
        Matcher matcher = PAYLOAD_KEY.matcher(body);
        assertThat(matcher.find()).isTrue();
        return matcher.group(1) + ":" + matcher.group(2);
    }

    private static void failOnly(String failingKey, int status) {
        ORDER_SERVICE.onRequest(request -> ORDER_SERVICE.respondWith(key(request.body()).equals(failingKey)
                ? status : 200));
    }

    private double sends(String result) {
        return MeterProbe.count(registry, "payment.outbox.sends", "result", result);
    }

    private void drain() {
        for (int i = 0; i < 100; i++) {
            if (sender.runOnce() == RunResult.IDLE) {
                return;
            }
        }
        throw new AssertionError("100바퀴 안에 끝나지 않았습니다");
    }

    @Test
    void idleWhenNothingToSend() {
        assertThat(sender.runOnce()).isEqualTo(RunResult.IDLE);
        assertThat(ORDER_SERVICE.received()).isEmpty();
    }

    /** O-5: 결제마다 순번대로 나간다. */
    @Test
    void sendsInOrder() {
        for (long payment = 1; payment <= 12; payment++) {
            insertPayment(payment);
            for (int sequence = 1; sequence <= 3; sequence++) {
                insertEvent(payment, sequence);
            }
        }
        double before = sends("SENT");

        drain();

        assertThat(states()).hasSize(36).containsOnly("SENT");
        assertThat(sends("SENT") - before).isEqualTo(36);
        for (long payment = 1; payment <= 12; payment++) {
            String prefix = payment + ":";
            assertThat(receivedKeys().stream().filter(k -> k.startsWith(prefix)))
                    .containsExactly(payment + ":1", payment + ":2", payment + ":3");
        }
        assertThat(ORDER_SERVICE.received().getFirst().body()).isEqualTo(payload(1, 1));
    }

    @Test
    void sentRowKeepsTimeAndCountAndClearsLease() {
        long id = insertPaidEvent(1);
        testTime.advance(Duration.ofSeconds(3));

        assertThat(sender.runOnce()).isEqualTo(RunResult.MORE);

        assertThat(row(id)).containsEntry("state", "SENT").containsEntry("attempt_count", 1)
                .containsEntry("sent_at", utc(testTime.now()));
        assertThat(row(id).get("lease_owner")).isNull();
        assertThat(row(id).get("lease_until")).isNull();
        assertThat(row(id).get("last_result")).isNull();
    }

    /** 응답을 기다리는 동안 DB 커넥션을 쥐지 않는다. */
    @Test
    void holdsNoConnectionWhileSending() {
        insertPaidEvent(1);
        List<Integer> active = new ArrayList<>();
        HikariDataSource pool = unwrap();
        ORDER_SERVICE.onRequest(request -> active.add(pool.getHikariPoolMXBean().getActiveConnections()));

        sender.runOnce();

        assertThat(active).containsExactly(0);
    }

    private HikariDataSource unwrap() {
        try {
            return dataSource.unwrap(HikariDataSource.class);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 한 바퀴는 선점에 한 번, 이벤트마다 기록에 한 번 커넥션을 빌린다. */
    @Test
    void borrowsOneConnectionForClaimAndOnePerEvent() {
        for (long payment = 1; payment <= 3; payment++) {
            insertPaidEvent(payment);
        }
        long before = MeterProbe.timerCount(registry, "hikaricp.connections.acquire");

        sender.runOnce();

        assertThat(MeterProbe.timerCount(registry, "hikaricp.connections.acquire") - before).isEqualTo(4);
    }

    /** O-6: 반영된 뒤 응답을 잃으면 같은 본문을 다시 보낸다. */
    @Test
    void lostResponse() {
        long id = insertPaidEvent(1);
        ORDER_SERVICE.disconnect();

        assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);
        assertThat(row(id)).containsEntry("state", "PENDING").containsEntry("last_result", "IO_ERROR");

        ORDER_SERVICE.reconnect();
        testTime.advance(Duration.ofSeconds(1));
        drain();

        assertResentWithTheSameBody(id);
    }

    /** O-6: 읽기 제한(2초)을 넘겨 느린 응답. */
    @Test
    void slowOrderService() {
        long id = insertPaidEvent(1);
        ORDER_SERVICE.delay(Duration.ofSeconds(3));

        assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);
        assertThat(row(id)).containsEntry("state", "PENDING").containsEntry("last_result", "TIMEOUT");

        ORDER_SERVICE.delay(Duration.ZERO);
        testTime.advance(Duration.ofSeconds(1));
        drain();

        assertResentWithTheSameBody(id);
    }

    private void assertResentWithTheSameBody(long id) {
        assertThat(row(id)).containsEntry("state", "SENT").containsEntry("attempt_count", 2);
        assertThat(ORDER_SERVICE.received()).hasSize(2);
        assertThat(ORDER_SERVICE.received().get(1).body().getBytes())
                .isEqualTo(ORDER_SERVICE.received().get(0).body().getBytes());
    }

    /** O-7: 선점이 넘어간 뒤 첫 작업자의 결과는 성공까지 모두 무시한다. */
    @Test
    void lateResultsAreIgnored() {
        long id = insertPaidEvent(1);
        store.claim("first", testTime.now(), Duration.ofSeconds(30), 10);
        testTime.advance(Duration.ofSeconds(31));
        assertThat(store.claim("second", testTime.now(), Duration.ofSeconds(30), 10)).hasSize(1);
        var taken = row(id);

        assertThat(store.markSent(id, "first", testTime.now())).isZero();
        assertThat(store.park(id, "first", "HTTP_422")).isZero();
        assertThat(store.reschedule(id, "first", "HTTP_500", testTime.now().plusSeconds(1))).isZero();
        assertThat(store.release(List.of(id), "first")).isZero();
        assertThat(row(id)).isEqualTo(taken);

        assertThat(store.markSent(id, "second", testTime.now())).isEqualTo(1);
        var sent = row(id);
        assertThat(store.reschedule(id, "second", "HTTP_500", testTime.now().plusSeconds(1))).isZero();
        assertThat(store.park(id, "first", "HTTP_422")).isZero();
        assertThat(row(id)).isEqualTo(sent);
    }

    /** 전송 도중 선점이 넘어가 결과를 기록하지 못하면 세지 않고, 격리나 실패가 아니라 무시했다고 남긴다. */
    @ParameterizedTest
    @CsvSource({"200, SENT, MORE", "422, PARKED, MORE", "500, RETRY, UNAVAILABLE"})
    void resultThatIsNotRecordedIsNotCounted(int status, String result, RunResult expected, CapturedOutput output) {
        long id = insertPaidEvent(1);
        ORDER_SERVICE.respondWith(status);
        ORDER_SERVICE.onRequest(request -> jdbcTemplate.update(
                "UPDATE outbox_event SET lease_owner = 'other' WHERE id = ?", id));
        double before = sends(result);

        assertThat(sender.runOnce()).isEqualTo(expected);

        assertThat(sends(result)).isEqualTo(before);
        assertThat(row(id)).containsEntry("state", "PENDING").containsEntry("attempt_count", 0)
                .containsEntry("lease_owner", "other");
        assertThat(output).contains("결제 이벤트 전송 결과 무시: eventId=E-1-1, paymentId=1, result=")
                .doesNotContain("결제 이벤트 격리").doesNotContain("결제 이벤트 전송 실패");
    }

    /** SENT나 PARKED에 선점자가 남아 있어도 기록하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"SENT", "PARKED"})
    void resultsAreRecordedOnlyOnPendingEvents(String state) {
        long id = insertPaidEvent(1);
        store.claim("owner", testTime.now(), Duration.ofSeconds(30), 10);
        jdbcTemplate.update("UPDATE outbox_event SET state = ?, sent_at = ? WHERE id = ?", state,
                state.equals("SENT") ? utc(testTime.now()) : null, id);

        assertThat(store.markSent(id, "owner", testTime.now())).isZero();
        assertThat(store.park(id, "owner", "HTTP_422")).isZero();
        assertThat(store.reschedule(id, "owner", "HTTP_500", testTime.now())).isZero();
        assertThat(store.release(List.of(id), "owner")).isZero();
    }

    /** 기한이 지났어도 아무도 가져가지 않았으면 기록한다. */
    @Test
    void expiredButUntakenLeaseStillRecords() {
        long id = insertPaidEvent(1);
        store.claim("owner", testTime.now(), Duration.ofSeconds(30), 10);
        testTime.advance(Duration.ofSeconds(31));

        assertThat(store.markSent(id, "owner", testTime.now())).isEqualTo(1);
    }

    /** O-7a: 선점이나 기록의 DB 오류 뒤에도 다음 바퀴가 돌고 이벤트가 나간다. */
    @Test
    void databaseErrorIsRetried() {
        long id = insertPaidEvent(1);
        doThrow(new IllegalStateException("선점 실패 재현")).when(store)
                .claim(anyString(), any(), any(), anyInt());
        assertThatThrownBy(() -> sender.runOnce()).hasMessageContaining("선점 실패 재현");
        reset(store);

        doThrow(new IllegalStateException("기록 실패 재현")).when(store).markSent(anyLong(), anyString(), any());
        assertThatThrownBy(() -> sender.runOnce()).hasMessageContaining("기록 실패 재현");
        reset(store);
        assertThat(sender.runOnce()).isEqualTo(RunResult.IDLE);
        testTime.advance(Duration.ofSeconds(31));
        drain();

        assertThat(row(id)).containsEntry("state", "SENT");
        assertThat(ORDER_SERVICE.received()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 409, 422})
    void rejectedIsParked(int status) {
        insertPayment(1);
        long first = insertEvent(1, 1);
        long second = insertEvent(1, 2);
        long other = insertPaidEvent(2);
        failOnly("1:1", status);
        double before = sends("PARKED");

        drain();

        assertThat(row(first)).containsEntry("state", "PARKED").containsEntry("last_result", "HTTP_" + status)
                .containsEntry("attempt_count", 1);
        assertThat(row(first).get("lease_owner")).isNull();
        assertThat(row(second)).containsEntry("state", "PENDING").containsEntry("attempt_count", 0);
        assertThat(row(other)).containsEntry("state", "SENT");
        assertThat(receivedKeys()).containsExactly("1:1", "2:1");
        assertThat(sends("PARKED") - before).isEqualTo(1);
    }

    @Test
    void unavailableStopsBatch() {
        long first = insertPaidEvent(1);
        long second = insertPaidEvent(2);
        long third = insertPaidEvent(3);
        var untouched = List.of(row(second), row(third));
        ORDER_SERVICE.respondWith(500);
        double before = sends("RETRY");

        assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);

        assertThat(receivedKeys()).containsExactly("1:1");
        assertThat(row(first)).containsEntry("state", "PENDING").containsEntry("last_result", "HTTP_500")
                .containsEntry("attempt_count", 1)
                .containsEntry("next_attempt_at", utc(testTime.now().plusSeconds(1)));
        assertThat(row(first).get("lease_owner")).isNull();
        // 시각, 횟수, 결과는 그대로이고 선점만 풀린다
        assertThat(List.of(row(second), row(third))).isEqualTo(untouched);
        assertThat(sends("RETRY") - before).isEqualTo(1);
    }

    /** O-9: 한 이벤트가 계속 실패해도 다른 결제의 이벤트는 모두 나간다. */
    @Test
    void poisonDoesNotBlock() {
        long poison = insertPaidEvent(1);
        for (long payment = 2; payment <= 21; payment++) {
            insertPaidEvent(payment);
        }
        failOnly("1:1", 500);

        for (int i = 0; i < 20 && countState("SENT") < 20; i++) {
            sender.runOnce();
            testTime.advance(Duration.ofSeconds(1));
        }

        assertThat(countState("SENT")).isEqualTo(20);
        assertThat(row(poison)).containsEntry("state", "PENDING").containsEntry("last_result", "HTTP_500");
    }

    /**
     * 계속 실패하는 이벤트가 여러 개(기본 스레드 수 4보다 많은 6개)여도 정상 이벤트는 모두 나간다.
     * 한 스레드에서 한 바퀴씩 돌리므로, 여러 스레드가 함께 도는 상황이 아니라 실패한 이벤트가 백오프로 밀려
     * 뒤의 이벤트에 자리를 내주는지를 본다.
     */
    @Test
    void severalFailingEventsDoNotBlockOthers() {
        int failing = 6;
        int healthy = 20;
        for (long payment = 1; payment <= failing + healthy; payment++) {
            insertPaidEvent(payment);
        }
        ORDER_SERVICE.onRequest(request -> ORDER_SERVICE.respondWith(
                Long.parseLong(key(request.body()).split(":")[0]) <= failing ? 500 : 200));

        for (int i = 0; i < 40 && countState("SENT") < healthy; i++) {
            sender.runOnce();
            testTime.advance(Duration.ofSeconds(1));
        }

        assertThat(countState("SENT")).isEqualTo(healthy);
        assertThat(jdbcTemplate.queryForList(
                "SELECT last_result FROM outbox_event WHERE state = 'PENDING'", String.class))
                .hasSize(failing).containsOnly("HTTP_500");
    }

    /** O-5: 여러 스레드가 함께 돌아도 결제마다 순번대로 도착한다. 도착 순서는 주문 서비스가 받은 순서다. */
    @Test
    void concurrentSendersKeepOrderPerPayment() throws Exception {
        int payments = 40;
        for (long payment = 1; payment <= payments; payment++) {
            insertPayment(payment);
            for (int sequence = 1; sequence <= 3; sequence++) {
                insertEvent(payment, sequence);
            }
        }
        // 처음 두 요청이 서로를 기다려, 전송이 실제로 겹친 채 진행되게 한다
        CountDownLatch overlapped = new CountDownLatch(2);
        AtomicBoolean timedOut = new AtomicBoolean();
        ORDER_SERVICE.onRequest(request -> {
            overlapped.countDown();
            try {
                if (!overlapped.await(5, TimeUnit.SECONDS)) {
                    timedOut.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        // 시계가 멈춰 있어, 한 요청이라도 읽기 제한을 넘겨 백오프가 걸리면 다시 선점되지 않는다.
        // 부하가 큰 환경에서 흔들리지 않도록 이 테스트는 제한 시간을 넉넉히 둔 전송기를 쓴다
        OutboxSender patient = senderWithTimeout(Duration.ofSeconds(20));
        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier barrier = new CyclicBarrier(threads);
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    // 다른 스레드가 선점한 동안에는 IDLE일 수 있어 남은 것이 없을 때까지 돈다
                    while (countState("PENDING") > 0 && System.nanoTime() < deadline) {
                        patient.runOnce();
                        Thread.yield();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(90, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(timedOut).isFalse();
        assertThat(states()).hasSize(payments * 3).containsOnly("SENT");
        List<String> received = receivedKeys();
        assertThat(received).hasSize(payments * 3);
        for (long payment = 1; payment <= payments; payment++) {
            String prefix = payment + ":";
            assertThat(received.stream().filter(k -> k.startsWith(prefix)))
                    .containsExactly(payment + ":1", payment + ":2", payment + ":3");
        }
    }

    @Test
    void backoff() {
        long id = insertPaidEvent(1);
        ORDER_SERVICE.respondWith(500);
        long[] delays = {1, 5, 15, 30, 30};

        for (int i = 0; i < delays.length; i++) {
            assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);

            assertThat(row(id)).containsEntry("attempt_count", i + 1)
                    .containsEntry("next_attempt_at", utc(testTime.now().plusSeconds(delays[i])));
            testTime.advance(Duration.ofSeconds(delays[i]).minusMillis(1));
            assertThat(sender.runOnce()).isEqualTo(RunResult.IDLE);
            testTime.advance(Duration.ofMillis(1));
        }
        assertThat(ORDER_SERVICE.received()).hasSize(delays.length);
    }

    /** 묶음 도중 선점 기한이 지나면 더 보내지 않고 나머지를 푼다. */
    @Test
    void expiredLeaseStopsBatch() {
        long first = insertPaidEvent(1);
        long second = insertPaidEvent(2);
        long third = insertPaidEvent(3);
        MutableClock clock = (MutableClock) testTime.clock();
        ORDER_SERVICE.onRequest(request -> clock.advance(Duration.ofSeconds(31)));

        assertThat(sender.runOnce()).isEqualTo(RunResult.MORE);

        assertThat(receivedKeys()).containsExactly("1:1");
        assertThat(row(first)).containsEntry("state", "SENT");
        for (long id : List.of(second, third)) {
            assertThat(row(id)).containsEntry("state", "PENDING").containsEntry("attempt_count", 0);
            assertThat(row(id).get("lease_owner")).isNull();
            assertThat(row(id).get("lease_until")).isNull();
        }
    }
}

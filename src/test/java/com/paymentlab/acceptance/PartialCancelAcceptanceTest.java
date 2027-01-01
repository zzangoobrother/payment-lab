package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** 품목 취소의 동시 요청(설계 C-4, C-5)과 서블릿 컨테이너가 본문을 다루는 방식. 실제 HTTP로 호출한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PartialCancelAcceptanceTest extends PartialCancelScenarios {

    private static final long TIMEOUT_SECONDS = 30;

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build();

    private record Reply(int status, String body) {
    }

    private Reply cancel(long paymentId, String key, String itemRef) throws Exception {
        HttpRequest request = HttpRequest
                .newBuilder(URI.create("http://localhost:" + port + "/v1/payments/" + paymentId + "/cancel"))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("{\"itemRefs\":[\"" + itemRef + "\"]}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body());
    }

    private HttpRequest.Builder cancelBuilder(long paymentId, String key) {
        return HttpRequest
                .newBuilder(URI.create("http://localhost:" + port + "/v1/payments/" + paymentId + "/cancel"))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Idempotency-Key", key);
    }

    private int send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /**
     * 첫 결제사 취소 호출을 release가 열릴 때까지 붙잡는다. 그 요청의 TX1은 이미 커밋됐으므로, 붙잡힌 동안 들어온
     * 요청은 반드시 진행 중인 취소를 만난다.
     */
    private CountDownLatch holdFirstProviderCancel() {
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false) && !release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("다른 요청이 도착하지 않았습니다");
            }
            return invocation.callRealMethod();
        }).when(gateway).cancel(any(CancellationRequest.class));
        return release;
    }

    private static <T> List<T> together(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<T>> futures = tasks.stream().map(task -> executor.submit(() -> {
                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return task.call();
            })).toList();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** C-4. */
    @Test
    void sameItemWithTwentyKeysIsCanceledOnce() throws Exception {
        long paymentId = paidExample("O-8201");

        CountDownLatch release = holdFirstProviderCancel();
        // 붙잡힌 한 건을 뺀 19건이 모두 답을 받은 뒤에 놓는다
        CountDownLatch others = new CountDownLatch(19);
        List<Reply> replies;
        try {
            replies = together(IntStream.range(0, 20)
                    .<Callable<Reply>>mapToObj(i -> () -> {
                        Reply reply = cancel(paymentId, "c4-" + i, "B");
                        others.countDown();
                        if (others.getCount() == 0) {
                            release.countDown();
                        }
                        return reply;
                    })
                    .toList());
        } finally {
            release.countDown();
        }

        assertThat(replies).extracting(Reply::status).containsOnly(200, 202);
        assertThat(replies).filteredOn(reply -> reply.status() == 202).hasSize(19);
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:26000:8000");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(26_000L);
        assertThat(restoreCount()).isEqualTo(1);
        assertThat(cancelIdempotencyRows()).isEqualTo(20);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** C-5. */
    @Test
    void differentItemsCanceledConcurrentlyAllComplete() throws Exception {
        long paymentId = paidItems("O-8202", 0, 10_000, item("A", 10_000, 0), item("B", 10_000, 0),
                item("C", 10_000, 0), item("D", 10_000, 0), item("E", 10_000, 0));

        CountDownLatch release = holdFirstProviderCancel();
        // 붙잡힌 한 건을 뺀 네 품목이 모두 409를 받은 뒤에 놓는다
        Set<String> refused = ConcurrentHashMap.newKeySet();
        List<Integer> statuses = together(List.of("A", "B", "C", "D", "E").stream()
                .<Callable<Integer>>map(itemRef -> () -> {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                    while (System.nanoTime() < deadline) {
                        Reply reply = cancel(paymentId, "c5-" + itemRef, itemRef);
                        if (reply.status() != 409 && reply.status() != 202) {
                            return reply.status();
                        }
                        assertThat(reply.body()).containsAnyOf("CANCEL_IN_PROGRESS", "CANCELING");
                        if (reply.status() == 409) {
                            assertThat(reply.body()).contains("CANCEL_IN_PROGRESS");
                            refused.add(itemRef);
                            if (refused.size() == 4) {
                                release.countDown();
                            }
                        }
                        Thread.sleep(20);
                    }
                    throw new IllegalStateException("취소가 끝나지 않았습니다: " + itemRef);
                })
                .toList());

        assertThat(refused).hasSize(4);
        assertThat(statuses).containsOnly(200);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:40000", "POINT:CANCELED:10000");
        assertThat(canceledItems(paymentId)).containsExactly("A", "B", "C", "D", "E");
        assertThat(cancelStates(paymentId)).hasSize(5).allMatch(state -> state.equals("COMPLETED:8000:2000"));
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(8_000L, 8_000L, 8_000L, 8_000L, 8_000L);
        assertThat(restoreCount()).isEqualTo(5);
        assertThat(pointBalance()).isEqualTo(10_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    private void assertNothingCanceled(long paymentId) {
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelStates(paymentId)).isEmpty();
        assertThat(cancelIdempotencyRows()).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isZero();
    }

    private static byte[] multipartItemB() {
        return ("--xx\r\nContent-Disposition: form-data; name=\"itemRefs\"\r\n\r\nB\r\n--xx--\r\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** multipart 본문이 "본문 없음"으로 읽히면 품목 하나를 고른 요청이 전액 취소가 된다. */
    @Test
    void multipartBodyWithLengthIsRejected() throws Exception {
        long paymentId = paidExample("O-8203");

        assertThat(send(cancelBuilder(paymentId, "m-1")
                .header("Content-Type", "multipart/form-data; boundary=xx")
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartItemB())))).isEqualTo(400);

        assertNothingCanceled(paymentId);
    }

    @Test
    void chunkedMultipartBodyIsRejected() throws Exception {
        long paymentId = paidExample("O-8204");

        assertThat(send(cancelBuilder(paymentId, "m-1")
                .header("Content-Type", "multipart/form-data; boundary=xx")
                // 길이를 알리지 않으면 chunked로 보낸다
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(multipartItemB())))))
                .isEqualTo(400);

        assertNothingCanceled(paymentId);
    }

    @Test
    void formBodyIsRejected() throws Exception {
        long paymentId = paidExample("O-8205");

        assertThat(send(cancelBuilder(paymentId, "f-1")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("itemRefs=B")))).isEqualTo(400);

        assertNothingCanceled(paymentId);
    }

    @Test
    void chunkedFormBodyIsRejected() throws Exception {
        long paymentId = paidExample("O-8208");

        assertThat(send(cancelBuilder(paymentId, "f-1")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(
                        "itemRefs=B".getBytes(StandardCharsets.UTF_8)))))).isEqualTo(400);

        assertNothingCanceled(paymentId);
    }

    @Test
    void jsonItemsAndEmptyBodyStillCancel() throws Exception {
        long paymentId = paidExample("O-8206");

        assertThat(cancel(paymentId, "j-1", "B").status()).isEqualTo(200);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        // 본문 없는 POST는 Content-Length: 0으로 나간다
        assertThat(send(cancelBuilder(paymentId, "j-2").POST(HttpRequest.BodyPublishers.noBody()))).isEqualTo(200);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:26000:8000", "COMPLETED:39000:12000");
    }

    /** Content-Length도 Transfer-Encoding도 없는 요청. HttpClient로는 만들 수 없어 소켓으로 보낸다. */
    @Test
    void requestWithoutLengthHeaderCancelsEverything() throws Exception {
        long paymentId = paidExample("O-8207");
        StringBuilder request = new StringBuilder("POST /v1/payments/" + paymentId + "/cancel HTTP/1.1\r\n"
                + "Host: localhost\r\nConnection: close\r\nIdempotency-Key: n-1\r\n");
        String[] headers = TestCallers.headers(TestCallers.MEMBER);
        for (int i = 0; i < headers.length; i += 2) {
            request.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
        }
        request.append("\r\n");

        assertThat(statusLine(request.toString())).startsWith("HTTP/1.1 200");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
    }

    private String statusLine(String request) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return response.lines().findFirst().orElse("");
        }
    }
}

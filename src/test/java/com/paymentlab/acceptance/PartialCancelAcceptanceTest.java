package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** 품목 취소의 동시 요청(설계 C-4, C-5). 실제 HTTP로 호출한다. */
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

        List<Reply> replies = together(IntStream.range(0, 20)
                .<Callable<Reply>>mapToObj(i -> () -> cancel(paymentId, "c4-" + i, "B"))
                .toList());

        assertThat(replies).extracting(Reply::status).allMatch(status -> status == 200 || status == 202)
                .contains(200);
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

        List<Integer> statuses = together(List.of("A", "B", "C", "D", "E").stream()
                .<Callable<Integer>>map(itemRef -> () -> {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                    while (System.nanoTime() < deadline) {
                        Reply reply = cancel(paymentId, "c5-" + itemRef, itemRef);
                        if (reply.status() != 409 && reply.status() != 202) {
                            return reply.status();
                        }
                        assertThat(reply.body()).containsAnyOf("CANCEL_IN_PROGRESS", "CANCELING");
                        Thread.sleep(20);
                    }
                    throw new IllegalStateException("취소가 끝나지 않았습니다: " + itemRef);
                })
                .toList());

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
}

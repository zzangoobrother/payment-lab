package com.paymentlab.recovery.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.recovery.application.AuthorizationInquiryHandler;
import com.paymentlab.recovery.application.ClaimedTask;
import com.paymentlab.recovery.application.ProviderHealth;
import com.paymentlab.recovery.application.ProviderSignal;
import com.paymentlab.recovery.application.RecoveryPuller;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 결제사 하나의 복구 루프(설계 5.4, 5.6). 여러 인스턴스는 같은 DB에 루프를 둘 만들어 흉내 낸다. */
@ExtendWith(OutputCaptureExtension.class)
class RecoveryLoopTest extends RecoveryScenarios {

    private static final Duration INTERVAL = Duration.ofSeconds(30);
    private static final int MAX_TASKS = 10;

    @Autowired
    RecoveryWorker worker;
    @Autowired
    RecoveryPuller puller;
    @Autowired
    AuthorizationInquiryHandler authorizationHandler;

    private final ProviderHealth health = new ProviderHealth(INTERVAL);

    @Test
    void outageThenAnswerPullsTheRest() {
        List<Sending> sendings = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
            sendings.add(sending);
        }
        testTime.advance(INTERVAL);
        Instant start = testTime.now();
        RecoveryLoop loop = loop("A", health);

        drain(loop);

        for (Sending sending : sendings) {
            assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        }
        assertThat(testTime.now()).isBeforeOrEqualTo(start.plusSeconds(1));
    }

    @Test
    void singleTaskIsConfirmedByProbe() {
        AtomicBoolean down = new AtomicBoolean(true);
        stubOutageWhile(down);
        Sending sending = prepareSending("O-1", "mock-approve");
        authorizeAtGateway(sending);
        RecoveryLoop loop = loop("A", health);
        // 결제 요청이 남긴 작업은 10초 뒤에 실행할 시각이 된다
        testTime.advance(Duration.ofSeconds(10));
        loop.runOnce();
        set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ofMinutes(5)));
        down.set(false);

        testTime.advance(Duration.ofMillis(29_999));
        loop.runOnce();
        assertThat(paymentStatus(sending.paymentId())).isNotEqualTo("PAID");

        testTime.advance(Duration.ofMillis(1));
        loop.runOnce();
        assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
    }

    @Test
    void circuitClosingPullsWithoutInquiry() {
        AtomicBoolean down = new AtomicBoolean(true);
        stubOutageWhile(down);
        List<Sending> sendings = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
            sendings.add(sending);
        }
        RecoveryLoop loop = loop("A", health);
        // 정찰 한 건이 응답 없이 끝난다. 다음 정찰까지 30초가 남는다
        loop.runOnce();
        testTime.advance(Duration.ofSeconds(1));
        down.set(false);
        List<Map<String, Object>> before = rows(sendings);

        closeCircuit("B");
        loop.runOnce();
        assertThat(rows(sendings)).isEqualTo(before);
        verify(gateway, times(1)).inquire(any());

        closeCircuit("A");
        assertThat(loop.runOnce()).isFalse();

        // 실행 시각이 5분 뒤였으므로 조회 전에 당겨졌을 때만 확정된다
        for (Sending sending : sendings) {
            assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        }
    }

    @Test
    void probeMovesPastTheTaskThatNeverAnswers() {
        Sending stuck = prepareSending("O-STUCK", "mock-approve");
        String stuckRequest = stuck.prepared().request().merchantRequestId();
        doAnswer(invocation -> {
            InquiryRequest request = invocation.getArgument(0);
            return request.merchantRequestId().equals(stuckRequest)
                    ? new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE)
                    : invocation.callRealMethod();
        }).when(gateway).inquire(any());
        // 응답하지 않는 거래를 next_run_at과 updated_at 모두 가장 앞에 둔다
        markNoResponse(stuck.attemptId(), Duration.ofMinutes(4));
        testTime.advance(Duration.ofSeconds(1));
        List<Sending> others = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
            others.add(sending);
        }
        // 첫 정찰이 실패한 시각이 다른 거래의 실패보다 나중이 되게 한다
        testTime.advance(Duration.ofSeconds(1));
        RecoveryLoop loop = loop("A", health);

        drain(loop);
        verify(gateway, times(1)).inquire(any());
        assertThat(health.suspect()).isTrue();

        testTime.advance(INTERVAL);
        drain(loop);

        for (Sending sending : others) {
            assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        }
        assertThat(paymentStatus(stuck.paymentId())).isNotEqualTo("PAID");
    }

    @Test
    void secondThreadDoesNotCallWhileTheFirstIsStillCalling() throws Exception {
        CountDownLatch calling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecoveryWorker slow = mock(RecoveryWorker.class);
        when(slow.runOnce(anyString(), anyString(), any())).thenAnswer(invocation -> {
            calling.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new RecoveryWorker.RunReport(MAX_TASKS, false);
        });
        health.circuitClosed(testTime.now());
        RecoveryPuller idle = mock(RecoveryPuller.class);
        when(idle.pull(anyString(), any())).thenReturn(new RecoveryPuller.PullResult(0, false, false));
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", slow, idle, health, MAX_TASKS,
                testTime.clock());

        CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(loop::runOnce);
        try {
            assertThat(calling.await(10, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Boolean> second = CompletableFuture.supplyAsync(loop::runOnce);
            assertThat(second.get(5, TimeUnit.SECONDS)).isFalse();
            verify(slow, times(1)).runOnce(anyString(), anyString(), any());
        } finally {
            release.countDown();
        }

        assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(loop.runOnce()).isTrue();
        verify(slow, times(2)).runOnce(anyString(), anyString(), any());
    }

    @Test
    void poisonTaskIsNeitherPulledNorProbed() {
        Sending poison = prepareSending("O-POISON", "mock-approve");
        String poisonRequest = poison.prepared().request().merchantRequestId();
        AtomicBoolean down = new AtomicBoolean();
        AtomicInteger poisonCalls = new AtomicInteger();
        doAnswer(invocation -> {
            InquiryRequest request = invocation.getArgument(0);
            if (request.merchantRequestId().equals(poisonRequest)) {
                poisonCalls.incrementAndGet();
                return new InquiryResult.Failed("MALFORMED_BODY");
            }
            if (down.get()) {
                return new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE);
            }
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());
        Sending first = prepareSending("O-1", "mock-approve");
        authorizeAtGateway(first);
        RecoveryLoop loop = loop("A", health);

        testTime.advance(Duration.ofSeconds(10));
        drain(loop);
        assertThat(paymentStatus(first.paymentId())).isEqualTo("PAID");
        assertPoison(poison, poisonCalls, 1, Duration.ofSeconds(15));
        testTime.advance(Duration.ofSeconds(1));
        drain(loop);
        assertPoison(poison, poisonCalls, 1, Duration.ofSeconds(14));

        testTime.advance(Duration.ofSeconds(14));
        drain(loop);
        assertPoison(poison, poisonCalls, 2, Duration.ofMinutes(1));

        // 1분을 기다리는 동안 장애와 회복이 지나간다. 당기기와 정찰 모두 남은 거래만 고른다
        List<Sending> outage = new ArrayList<>();
        for (int i = 2; i < 4; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            outage.add(sending);
        }
        testTime.advance(Duration.ofSeconds(10));
        down.set(true);
        drain(loop);
        assertThat(health.suspect()).isTrue();
        for (Sending sending : outage) {
            set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ofMinutes(5)));
        }
        down.set(false);
        testTime.advance(INTERVAL);
        drain(loop);
        for (Sending sending : outage) {
            assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        }
        assertPoison(poison, poisonCalls, 2, Duration.ofSeconds(20));

        // 재시작: 상태가 의심으로 돌아가도 정찰 대상이 아니다
        RecoveryLoop restarted = loop("A", new ProviderHealth(INTERVAL));
        drain(restarted);
        assertPoison(poison, poisonCalls, 2, Duration.ofSeconds(20));

        testTime.advance(Duration.ofSeconds(20));
        drain(restarted);
        assertPoison(poison, poisonCalls, 3, Duration.ofMinutes(5));
        testTime.advance(Duration.ofMinutes(5));
        drain(restarted);
        assertPoison(poison, poisonCalls, 4, Duration.ofMinutes(5));
    }

    private void assertPoison(Sending poison, AtomicInteger calls, int expectedCalls, Duration dueIn) {
        assertThat(calls.get()).isEqualTo(expectedCalls);
        assertThat(taskRow(poison.attemptId()).get("next_run_at")).isEqualTo(utcAfter(dueIn));
    }

    @Test
    void alternatingSignalsPullAtMostOncePerInterval() {
        List<Instant> calls = alternate("O-", false);

        assertThat(calls).hasSizeGreaterThanOrEqualTo(3);
        assertSpacedByInterval(calls);
    }

    @Test
    void alternatingSignalsWithNothingToPullAreAlsoSpaced() {
        List<Instant> calls = alternate("N-", true);

        assertThat(calls).hasSizeGreaterThanOrEqualTo(3);
        assertSpacedByInterval(calls);
    }

    private static void assertSpacedByInterval(List<Instant> calls) {
        for (int i = 1; i < calls.size(); i++) {
            assertThat(Duration.between(calls.get(i - 1), calls.get(i))).isGreaterThanOrEqualTo(INTERVAL);
        }
    }

    /**
     * 1초마다 새 작업 하나를 실행할 시각으로 만들고, 조회 결과를 초의 홀짝에 따라 응답 없음과 승인으로 번갈아 준다.
     * 120초 동안 pull이 불린 시각을 돌려준다. finishLeftovers면 남은 작업을 매번 끝내 당길 것이 없게 한다.
     */
    private List<Instant> alternate(String prefix, boolean finishLeftovers) {
        AtomicInteger second = new AtomicInteger();
        AtomicInteger approvals = new AtomicInteger();
        doAnswer(invocation -> second.get() % 2 == 0
                ? new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE)
                : new InquiryResult.Approved("ext-" + approvals.incrementAndGet(), Money.won(AMOUNT)))
                .when(gateway).inquire(any());
        List<Instant> calls = new ArrayList<>();
        AtomicInteger pulled = new AtomicInteger();
        RecoveryPuller recording = mock(RecoveryPuller.class, AdditionalAnswers.delegatesTo(puller));
        doAnswer(invocation -> {
            calls.add(testTime.now());
            RecoveryPuller.PullResult result = puller.pull(invocation.getArgument(0), invocation.getArgument(1));
            pulled.addAndGet(result.pulled());
            return result;
        }).when(recording).pull(anyString(), any());
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", worker, recording, health, MAX_TASKS,
                testTime.clock());

        for (int i = 0; i < 120; i++) {
            second.set(i);
            Sending sending = prepareSending(prefix + i, "mock-approve");
            set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ZERO));
            loop.runOnce();
            if (finishLeftovers) {
                jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE state = 'PENDING'");
            }
            testTime.advance(Duration.ofSeconds(1));
        }
        if (finishLeftovers) {
            assertThat(pulled.get()).isZero();
        } else {
            assertThat(pulled.get()).isPositive();
        }
        return calls;
    }

    @Test
    void idleInstanceDoesNotPullDuringOutage() {
        stubInquiry(new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        ProviderHealth idle = new ProviderHealth(INTERVAL);
        idle.circuitClosed(testTime.now());
        RecoveryLoop x = loop("A", idle);
        List<Sending> sendings = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            sendings.add(prepareSending("O-" + i, "mock-approve"));
        }
        testTime.advance(Duration.ofSeconds(10));
        loop("A", health).runOnce();
        verify(gateway, times(3)).inquire(any());
        // 긴 간격으로 밀린 작업을 흉내 낸다
        for (Sending sending : sendings) {
            set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ofHours(1)));
        }
        List<Object> nextRuns = rows(sendings).stream().map(row -> row.get("next_run_at")).toList();

        List<Instant> callTimes = new ArrayList<>();
        int seen = 3;
        for (int i = 0; i < 300; i++) {
            x.runOnce();
            int count = inquiryCount();
            assertThat(count - seen).isLessThanOrEqualTo(1);
            if (count > seen) {
                callTimes.add(testTime.now());
                seen = count;
            }
            testTime.advance(Duration.ofSeconds(1));
        }

        assertThat(callTimes).hasSize(10);
        assertSpacedByInterval(callTimes);
        assertThat(idle.suspect()).isTrue();
        assertThat(rows(sendings).stream().map(row -> row.get("next_run_at")).toList()).isEqualTo(nextRuns);
    }

    @Test
    void partlyFailedPullStillCountsTowardInterval() {
        health.circuitClosed(testTime.now());
        RecoveryPuller partly = mock(RecoveryPuller.class);
        when(partly.pull(anyString(), any())).thenReturn(new RecoveryPuller.PullResult(100, false, true));
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", worker, partly, health, MAX_TASKS,
                testTime.clock());

        loop.runOnce();
        testTime.advance(Duration.ofMillis(29_999));
        loop.runOnce();
        verify(partly, times(1)).pull(anyString(), any());
        testTime.advance(Duration.ofMillis(1));
        loop.runOnce();
        verify(partly, times(2)).pull(anyString(), any());

        // 하나도 커밋하지 못했으면 같은 바퀴에서는 다시 하지 않고 다음 바퀴에 다시 한다
        when(partly.pull(anyString(), any())).thenReturn(new RecoveryPuller.PullResult(0, false, true));
        testTime.advance(INTERVAL);
        loop.runOnce();
        verify(partly, times(3)).pull(anyString(), any());
        loop.runOnce();
        verify(partly, times(4)).pull(anyString(), any());
    }

    @Test
    void circuitClosingDuringPullIsKept() throws Exception {
        health.circuitClosed(testTime.now());
        List<Sending> sendings = new ArrayList<>();
        testTime.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 2; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
            sendings.add(sending);
        }
        CountDownLatch pulledOnce = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<RecoveryPuller.PullResult> results = new ArrayList<>();
        RecoveryPuller held = mock(RecoveryPuller.class, AdditionalAnswers.delegatesTo(puller));
        doAnswer(invocation -> {
            RecoveryPuller.PullResult result = puller.pull(invocation.getArgument(0), invocation.getArgument(1));
            results.add(result);
            if (results.size() == 1) {
                pulledOnce.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(held).pull(anyString(), any());
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", worker, held, health, MAX_TASKS,
                testTime.clock());

        CompletableFuture<Boolean> round = CompletableFuture.supplyAsync(loop::runOnce);
        assertThat(pulledOnce.await(10, TimeUnit.SECONDS)).isTrue();
        testTime.advance(Duration.ofSeconds(1));
        closeCircuit("A");
        release.countDown();
        round.get(10, TimeUnit.SECONDS);
        drain(loop);

        assertThat(results.getFirst()).isEqualTo(new RecoveryPuller.PullResult(0, true, false));
        assertThat(health.suspect()).isFalse();
        for (Sending sending : sendings) {
            assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        }
    }

    @Test
    void answerBetweenProbeClaimAndTimeoutDoesNotPull() {
        Sending sending = prepareSending("O-1", "mock-approve");
        markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
        ClaimedTask probe = claimer.claimProbe("y", "A").orElseThrow();
        testTime.advance(Duration.ofSeconds(1));
        health.called(ProviderSignal.ANSWERED, testTime.now());
        testTime.advance(Duration.ofSeconds(1));
        authorizationHandler.apply(probe,
                new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        Map<String, Object> before = taskRow(sending.attemptId());

        loop("A", health).runOnce();

        assertThat(health.suspect()).isTrue();
        assertThat(taskRow(sending.attemptId())).isEqualTo(before);
        verify(gateway, never()).inquire(any());
    }

    @Test
    void crashedProberTaskIsRecovered() {
        Sending sending = prepareSending("O-1", "mock-approve");
        authorizeAtGateway(sending);
        markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
        ClaimedTask abandoned = claimer.claimProbe("y", "A").orElseThrow();
        testTime.advance(Duration.ofSeconds(1));
        health.circuitClosed(testTime.now());
        RecoveryLoop x = loop("A", health);

        x.runOnce();
        assertThat(paymentStatus(sending.paymentId())).isNotEqualTo("PAID");

        testTime.advance(Duration.ofSeconds(30));
        drain(x);
        assertThat(paymentStatus(sending.paymentId())).isEqualTo("PAID");
        Map<String, Object> done = taskRow(sending.attemptId());

        authorizationHandler.apply(abandoned,
                new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
        assertThat(taskRow(sending.attemptId())).isEqualTo(done);
    }

    @Test
    void fullRunContinuesOnlyWhenAlive() {
        AtomicBoolean down = new AtomicBoolean();
        doAnswer(invocation -> down.get()
                ? new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE)
                : new InquiryResult.NotFound()).when(gateway).inquire(any());
        RecoveryLoop loop = loop("A", health);

        prepareDue("A-", MAX_TASKS + 1);
        assertThat(loop.runOnce()).isTrue();
        // 남은 한 건
        assertThat(loop.runOnce()).isFalse();

        prepareDue("B-", 3);
        assertThat(loop.runOnce()).isFalse();

        down.set(true);
        prepareDue("C-", MAX_TASKS + 1);
        assertThat(loop.runOnce()).isFalse();
    }

    @Test
    void claimFailureDoesNotContinue() {
        stubInquiry(new InquiryResult.NotFound());
        health.circuitClosed(testTime.now());
        prepareDue("A-", 1);
        doAnswer(invocation -> {
            throw new IllegalStateException("선점 실패");
        }).when(claimer).claimNext(anyString(), anyString(), any());

        assertThat(loop("A", health).runOnce()).isFalse();
    }

    @Test
    void unexpectedErrorKeepsLoopAlive(CapturedOutput output) {
        RecoveryPuller brokenPuller = mock(RecoveryPuller.class);
        when(brokenPuller.pull(anyString(), any()))
                .thenThrow(new IllegalStateException("secret-puller"))
                .thenReturn(new RecoveryPuller.PullResult(0, false, false));
        health.circuitClosed(testTime.now());
        assertFailsOnceThenRecovers(RecoveryLoop.connected(providerCircuits, "A", worker, brokenPuller, health,
                MAX_TASKS, testTime.clock()), output, "secret-puller");

        RecoveryWorker brokenWorker = mock(RecoveryWorker.class);
        when(brokenWorker.runOnce(anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("secret-worker"))
                .thenReturn(new RecoveryWorker.RunReport(MAX_TASKS, false));
        ProviderHealth alive = new ProviderHealth(INTERVAL);
        alive.circuitClosed(testTime.now());
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", brokenWorker, puller, alive, MAX_TASKS,
                testTime.clock());
        assertFailsOnceThenRecovers(loop, output, "secret-worker");
        assertThat(loop.runOnce()).isTrue();
    }

    private static void assertFailsOnceThenRecovers(RecoveryLoop loop, CapturedOutput output, String secret) {
        int before = output.getAll().length();

        assertThat(loop.runOnce()).isFalse();

        String logged = output.getAll().substring(before);
        assertThat(logged.lines().filter(line -> line.contains("ERROR")).toList()).singleElement()
                .asString().contains("provider=A", "IllegalStateException");
        assertThat(logged).doesNotContain(secret);
        int afterFailure = output.getAll().length();
        loop.runOnce();
        assertThat(output.getAll().substring(afterFailure)).doesNotContain("ERROR");
    }

    @Test
    void pullIsLoggedOnceWithProviderAndCount(CapturedOutput output) {
        for (int i = 0; i < 2; i++) {
            Sending sending = prepareSending("O-" + i, "mock-approve");
            authorizeAtGateway(sending);
            markNoResponse(sending.attemptId(), Duration.ofMinutes(5));
        }
        testTime.advance(Duration.ofSeconds(1));
        health.circuitClosed(testTime.now());
        RecoveryLoop loop = loop("A", health);

        drain(loop);
        testTime.advance(INTERVAL);
        drain(loop);

        assertThat(output.getAll()).containsOnlyOnce("밀린 복구 조회를 앞당겼습니다")
                .contains("밀린 복구 조회를 앞당겼습니다: provider=A, count=2");
    }

    private RecoveryLoop loop(String provider, ProviderHealth state) {
        return RecoveryLoop.connected(providerCircuits, provider, worker, puller, state, MAX_TASKS,
                testTime.clock());
    }

    /** 이어 달릴 것이 없을 때까지 돈다. */
    private static void drain(RecoveryLoop loop) {
        for (int i = 0; i < 20; i++) {
            if (!loop.runOnce()) {
                return;
            }
        }
        throw new AssertionError("루프가 멈추지 않습니다");
    }

    private void closeCircuit(String provider) {
        CircuitBreaker circuit = providerCircuits.circuitBreaker(provider);
        circuit.transitionToOpenState();
        circuit.transitionToHalfOpenState();
        circuit.transitionToClosedState();
    }

    private void stubOutageWhile(AtomicBoolean down) {
        doAnswer(invocation -> down.get()
                ? new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE)
                : invocation.callRealMethod()).when(gateway).inquire(any());
    }

    private void prepareDue(String prefix, int count) {
        for (int i = 0; i < count; i++) {
            Sending sending = prepareSending(prefix + i, "mock-approve");
            set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ZERO));
        }
    }

    private int inquiryCount() {
        ArgumentCaptor<InquiryRequest> captor = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, atLeast(0)).inquire(captor.capture());
        return captor.getAllValues().size();
    }

    private List<Map<String, Object>> rows(List<Sending> sendings) {
        return sendings.stream().map(sending -> taskRow(sending.attemptId())).toList();
    }

    private void markNoResponse(long attemptId, Duration dueIn) {
        set(attemptId, "last_outcome = 'NO_RESPONSE', retry_count = 1, next_run_at = ?, updated_at = ?",
                utcAfter(dueIn), utcAfter(Duration.ZERO));
    }

    private LocalDateTime utcAfter(Duration wait) {
        return LocalDateTime.ofInstant(testTime.now().plus(wait), ZoneOffset.UTC);
    }

    private void set(long attemptId, String assignments, Object... args) {
        Object[] all = new Object[args.length + 1];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = attemptId;
        jdbcTemplate.update("UPDATE recovery_task SET " + assignments + " WHERE attempt_id = ?", all);
    }

    @Test
    void interruptedLoopDoesNotStartPull() {
        health.circuitClosed(testTime.now());
        RecoveryPuller unused = mock(RecoveryPuller.class);
        RecoveryLoop loop = RecoveryLoop.connected(providerCircuits, "A", worker, unused, health, MAX_TASKS,
                testTime.clock());

        boolean more;
        boolean interrupted;
        Thread.currentThread().interrupt();
        try {
            more = loop.runOnce();
        } finally {
            interrupted = Thread.interrupted();
        }

        assertThat(interrupted).isTrue();
        assertThat(more).isFalse();
        verify(unused, never()).pull(anyString(), any());
    }
}

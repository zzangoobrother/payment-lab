package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 두 스케줄러를 켠 별도 컨텍스트(CH-22). 컨텍스트가 캐시에 남으면 켜 둔 스케줄러가 뒤 테스트의 공유 DB에 행과 실행
 * 기록을 만들므로 끝나면 닫는다.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {"settlement.schedule.enabled=true", "settlement.schedule.start-date=2026-12-16",
        "settlement.schedule.poll-interval=200ms", "payment.recovery.enabled=true",
        "payment.recovery.poll-interval=200ms"})
class SettlementSchedulerIntegrationTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    BusinessCalendar calendar;
    @Autowired
    SettlementScheduler scheduler;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    RecoveryWorker recoveryWorker;

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicBoolean refuse = new AtomicBoolean();

    @AfterEach
    void stopTheHeldTick() throws InterruptedException {
        // 다음 주기를 먼저 막는다. 스파이는 테스트 메서드 뒤에 초기화되므로 그때 도는 주기가 없어야 한다.
        // 붙잡힌 주기는 단계를 실행하지 않고 끝내게 하고 lease가 비기를 기다린다
        scheduler.stop();
        refuse.set(true);
        release.countDown();
        await(() -> jdbcTemplate.queryForObject(
                "SELECT lease_owner FROM settlement_schedule_state WHERE id = 1", String.class) == null);
    }

    @Test
    void sharedSchedulerKeepsRunningRecoveryWhileATickIsHeld() throws InterruptedException {
        doAnswer(invocation -> {
            held.countDown();
            assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
            if (refuse.get()) {
                throw new IllegalStateException("테스트 종료: 단계를 실행하지 않는다");
            }
            return null;
        }).when(hooks).beforeChainStep(any(), any(), any());

        testTime.set(calendar.endOf(DAY).plus(Duration.ofMinutes(10)));
        assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
        long before = recoveryRuns();

        await(() -> recoveryRuns() >= before + 2);

        // 주기는 여전히 붙잡혀 있다
        assertThat(release.getCount()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_job_run", Long.class)).isZero();
    }

    private long recoveryRuns() {
        return mockingDetails(recoveryWorker).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("runOnce"))
                .count();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(5);
        while (!condition.getAsBoolean() && Instant.now().isBefore(deadline)) {
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}

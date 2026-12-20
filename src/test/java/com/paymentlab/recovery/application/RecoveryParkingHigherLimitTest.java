package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** max-apply-failures를 올렸을 때 재예약 간격이 5초 -> 15초 -> 60초 -> 300초(상한)로 이어지는지 확인한다. */
@TestPropertySource(properties = "payment.recovery.max-apply-failures=6")
class RecoveryParkingHigherLimitTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";
    private static final String FMT = "'%Y-%m-%dT%H:%i:%sZ'";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void higherLimitUsesCappedBackoff() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doThrow(
                new IllegalStateException("apply-boom")).when(applier).approve(any(), any(), any(), any(), any()));
        testTime.advance(Duration.ofSeconds(10));

        // 실패 1~5회는 5초, 15초, 60초, 300초, 300초 뒤로 재예약된다
        List<Long> expectedDelays = List.of(5L, 15L, 60L, 300L, 300L);
        for (int i = 0; i < expectedDelays.size(); i++) {
            Instant now = testTime.now();
            worker.runOnce(OWNER);
            String nextRunAt = jdbcTemplate.queryForObject(
                    "SELECT DATE_FORMAT(next_run_at, " + FMT + ") FROM recovery_task WHERE attempt_id = ?",
                    String.class, s.attemptId());
            assertThat(nextRunAt).as("실패 %d회 뒤 재예약", i + 1)
                    .isEqualTo(now.plusSeconds(expectedDelays.get(i)).toString());
            assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PENDING");
            testTime.set(Instant.parse(nextRunAt));
        }

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PARKED");
        assertThat(task.get("apply_failure_count")).isEqualTo(6);
    }
}

package com.paymentlab.recovery.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/** 스케줄러를 켠 별도 컨텍스트. 종료 시 컨텍스트를 닫아 공유 DB를 계속 폴링하지 않게 한다. */
@TestPropertySource(properties = {"payment.recovery.enabled=true", "payment.recovery.poll-interval=200ms"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RecoverySchedulerTest extends RecoveryScenarios {

    @Test
    void schedulerAutomaticallyRecoversDueTask() throws InterruptedException {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));

        Instant deadline = Instant.now().plusSeconds(10);
        while (Instant.now().isBefore(deadline) && !"PAID".equals(paymentStatus(s.paymentId()))) {
            Thread.sleep(100);
        }

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }
}

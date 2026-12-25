package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class SettlementJobRunTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");

    @Test
    void failRequiresFailureCodeAndLeavesRunUntouchedWithoutIt() {
        SettlementJobRun run = SettlementJobRun.start(JobType.RECONCILE, LocalDate.parse("2026-12-15"), "*", "ops",
                "테스트", NOW.plusSeconds(600), NOW);

        for (String code : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> run.fail(NOW, code, null))
                    .as("%s", code)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(run.status()).isEqualTo(JobRunStatus.RUNNING);
        assertThat(run.finishedAt()).isNull();

        run.fail(NOW, "INTERNAL_ERROR", null);

        assertThat(run.status()).isEqualTo(JobRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(run.failureDetail()).isNull();
    }
}

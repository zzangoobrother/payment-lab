package com.paymentlab.shared.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.SQLException;
import java.time.Duration;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;

class SqlFailureSummaryTest {

    private static final String SENTINEL = "SENTINEL-VALUE-123";

    @Test
    void constraintViolationIncludesNameSqlStateAndCode() {
        SQLException cause = new SQLException("Duplicate entry '" + SENTINEL + "'", "23000", 1062);
        ConstraintViolationException violation = new ConstraintViolationException(
                "could not execute " + SENTINEL, cause, "insert ...", "payment_entry.uk_payment_entry_source_ref");
        RuntimeException wrapped = new IllegalStateException("wrap " + SENTINEL, violation);

        String summary = SqlFailureSummary.of(wrapped);

        assertThat(summary).isEqualTo(", constraint=payment_entry.uk_payment_entry_source_ref, sqlState=23000, errorCode=1062");
        assertThat(summary).doesNotContain(SENTINEL);
    }

    @Test
    void plainSqlExceptionIncludesSqlStateAndCodeOnly() {
        RuntimeException wrapped = new RuntimeException(SENTINEL,
                new SQLException("Deadlock found " + SENTINEL, "40001", 1213));

        String summary = SqlFailureSummary.of(wrapped);

        assertThat(summary).isEqualTo(", sqlState=40001, errorCode=1213");
        assertThat(summary).doesNotContain(SENTINEL);
    }

    @Test
    void noSqlCauseReturnsEmpty() {
        assertThat(SqlFailureSummary.of(new IllegalStateException(SENTINEL, new RuntimeException(SENTINEL)))).isEmpty();
    }

    @Test
    void cyclicCauseChainTerminates() {
        // initCause는 순환을 막으므로 getCause를 오버라이드해 a -> b -> a 순환을 직접 만든다
        RuntimeException[] other = new RuntimeException[1];
        RuntimeException a = new RuntimeException("a") {
            @Override
            public synchronized Throwable getCause() {
                return other[0];
            }
        };
        RuntimeException b = new RuntimeException("b") {
            @Override
            public synchronized Throwable getCause() {
                return a;
            }
        };
        other[0] = b;

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThat(SqlFailureSummary.of(a)).isEmpty());
    }
}

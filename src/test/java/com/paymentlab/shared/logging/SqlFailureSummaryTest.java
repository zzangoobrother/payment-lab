package com.paymentlab.shared.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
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
        SQLException a = new SQLException("a", "08S01", 1);
        SQLException b = new SQLException("b", "08S01", 2);
        a.initCause(b);
        b.setNextException(a);

        assertThat(SqlFailureSummary.of(a)).isEqualTo(", sqlState=08S01, errorCode=1");
    }
}

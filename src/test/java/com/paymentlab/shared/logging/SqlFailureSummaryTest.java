package com.paymentlab.shared.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.SQLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

        assertThat(summary).isEqualTo(", constraint=uk_payment_entry_source_ref, sqlState=23000, errorCode=1062");
        assertThat(summary).doesNotContain(SENTINEL);
    }

    private static String summaryWithConstraintName(String name) {
        SQLException cause = new SQLException("Duplicate entry", "23000", 1062);
        return SqlFailureSummary.of(new ConstraintViolationException("m", cause, "insert ...", name));
    }

    @Test
    void allowedNameWithoutPrefixIsPrintedCanonically() {
        assertThat(summaryWithConstraintName("uk_idempotency_scope_operation_key"))
                .isEqualTo(", constraint=uk_idempotency_scope_operation_key, sqlState=23000, errorCode=1062");
    }

    @Test
    void unknownConstraintNameIsReplacedWithUnknown() {
        assertThat(summaryWithConstraintName("some_unknown_constraint"))
                .isEqualTo(", constraint=UNKNOWN, sqlState=23000, errorCode=1062");
    }

    @Test
    void sentinelConstraintNameIsNeverPrinted() {
        assertThat(summaryWithConstraintName(SENTINEL)).doesNotContain(SENTINEL).contains("constraint=UNKNOWN");
    }

    @Test
    void arbitraryPrefixOnAllowedNameIsRejected() {
        assertThat(summaryWithConstraintName("SENTINEL.uk_payment_entry_source_ref"))
                .doesNotContain("SENTINEL").contains("constraint=UNKNOWN");
        assertThat(summaryWithConstraintName("xpayment_entry.uk_payment_entry_source_ref"))
                .doesNotContain("xpayment_entry").contains("constraint=UNKNOWN");
        // 다른 테이블의 접두사도 허용하지 않는다
        assertThat(summaryWithConstraintName("payment.uk_payment_entry_source_ref")).contains("constraint=UNKNOWN");
        assertThat(summaryWithConstraintName("payment_entry.uk_payment_entry_source_ref.extra"))
                .contains("constraint=UNKNOWN");
    }

    @Test
    void nullConstraintNameOmitsConstraint() {
        assertThat(summaryWithConstraintName(null)).isEqualTo(", sqlState=23000, errorCode=1062");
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

    private static String summaryOfMessage(String message, int errorCode) {
        return SqlFailureSummary.of(new RuntimeException(SENTINEL, new SQLException(message, "23000", errorCode)));
    }

    @Test
    void duplicateKeyMessageYieldsConstraintNameWithoutHibernate() {
        String expected = ", constraint=uk_acquisition_request_entry, sqlState=23000, errorCode=1062";
        assertThat(summaryOfMessage("Duplicate entry '" + SENTINEL
                + "' for key 'acquisition_request.uk_acquisition_request_entry'", 1062)).isEqualTo(expected);
        assertThat(summaryOfMessage("Duplicate entry '7' for key 'uk_acquisition_request_entry'", 1062))
                .isEqualTo(expected);
    }

    @Test
    void checkAndForeignKeyMessagesYieldConstraintName() {
        assertThat(summaryOfMessage("Check constraint 'chk_orders_amount' is violated.", 3819))
                .isEqualTo(", constraint=chk_orders_amount, sqlState=23000, errorCode=3819");
        assertThat(summaryOfMessage("Cannot delete or update a parent row: a foreign key constraint fails "
                + "(`payment_lab`.`payment_leg`, CONSTRAINT `fk_payment_leg_payment` FOREIGN KEY (`payment_id`) "
                + "REFERENCES `payment` (`id`))", 1451))
                .isEqualTo(", constraint=fk_payment_leg_payment, sqlState=23000, errorCode=1451");
        assertThat(summaryOfMessage("Cannot add or update a child row: a foreign key constraint fails "
                + "(`payment_lab`.`payment_leg`, CONSTRAINT `fk_payment_leg_payment` FOREIGN KEY (`payment_id`) "
                + "REFERENCES `payment` (`id`))", 1452))
                .isEqualTo(", constraint=fk_payment_leg_payment, sqlState=23000, errorCode=1452");
    }

    @Test
    void nameOutsideAllowListFromMessageIsUnknown() {
        assertThat(summaryOfMessage("Duplicate entry '1' for key 'orders.PRIMARY'", 1062))
                .contains("constraint=UNKNOWN").doesNotContain("PRIMARY");
        assertThat(summaryOfMessage("Check constraint '" + SENTINEL + "' is violated.", 3819))
                .contains("constraint=UNKNOWN").doesNotContain(SENTINEL);
    }

    @Test
    void duplicatedValueCannotChooseConstraintName() {
        // 값에 진짜처럼 보이는 구간을 넣어도 메시지 끝의 이름만 읽는다
        String value = "v' for key 'uk_payment_entry_source_ref";
        assertThat(summaryOfMessage("Duplicate entry '" + value + "' for key 'orders.uk_orders_channel_order_ref'", 1062))
                .isEqualTo(", constraint=uk_orders_channel_order_ref, sqlState=23000, errorCode=1062");
        assertThat(summaryOfMessage("Duplicate entry '" + value + "' for key 'orders.PRIMARY'", 1062))
                .contains("constraint=UNKNOWN");
        // 끝이 잘린 메시지에서는 값 안의 구간을 이름으로 읽지 않는다
        assertThat(summaryOfMessage("Duplicate entry '" + value + "' and more", 1062))
                .isEqualTo(", sqlState=23000, errorCode=1062");
        // 코드가 다른 형태의 구간은 읽지 않는다
        assertThat(summaryOfMessage("Duplicate entry 'Check constraint 'chk_orders_amount' CONSTRAINT "
                + "`fk_payment_leg_payment`' and more", 1062)).isEqualTo(", sqlState=23000, errorCode=1062");
    }

    @Test
    void messageIsNotReadForOtherCodes() {
        assertThat(summaryOfMessage("Deadlock for key 'uk_orders_channel_order_ref'", 1213))
                .isEqualTo(", sqlState=23000, errorCode=1213");
        assertThat(summaryOfMessage(null, 1062)).isEqualTo(", sqlState=23000, errorCode=1062");
    }

    @Test
    void hibernateViolationWithoutNameDoesNotFallBackToMessage() {
        SQLException cause = new SQLException("Duplicate entry '1' for key 'orders.uk_orders_channel_order_ref'",
                "23000", 1062);
        assertThat(SqlFailureSummary.of(new ConstraintViolationException("m", cause, "insert ...", null)))
                .isEqualTo(", sqlState=23000, errorCode=1062");
    }

    @Test
    void allowListMatchesConstraintsDefinedInMigrations() throws Exception {
        Map<String, String> defined = new HashMap<>();
        Pattern table = Pattern.compile("(?:CREATE|ALTER) TABLE (\\w+)");
        Pattern constraint = Pattern.compile("CONSTRAINT (\\w+)");
        try (var files = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (Path file : files.toList()) {
                String currentTable = null;
                for (String line : Files.readAllLines(file)) {
                    Matcher t = table.matcher(line);
                    if (t.find()) {
                        currentTable = t.group(1);
                    }
                    Matcher c = constraint.matcher(line);
                    if (c.find() && (line.trim().startsWith("CONSTRAINT") || line.trim().startsWith("ADD CONSTRAINT"))) {
                        defined.put(c.group(1), currentTable);
                    }
                }
            }
        }

        assertThat(SqlFailureSummary.ALLOWED_CONSTRAINTS).isEqualTo(defined);
    }

    @Test
    void phase2bConstraintsArePrintedCanonically() {
        assertThat(summaryWithConstraintName("uk_payment_entry_leg_action"))
                .isEqualTo(", constraint=uk_payment_entry_leg_action, sqlState=23000, errorCode=1062");
        assertThat(summaryWithConstraintName("payment_entry.uk_payment_entry_leg_action"))
                .contains("constraint=uk_payment_entry_leg_action");
        assertThat(summaryWithConstraintName("chk_recovery_task_parked"))
                .contains("constraint=chk_recovery_task_parked");
        assertThat(summaryWithConstraintName("recovery_task.chk_recovery_task_parked"))
                .contains("constraint=chk_recovery_task_parked");
        // 테이블이 다르면 거부한다
        assertThat(summaryWithConstraintName("orders.chk_recovery_task_parked")).contains("constraint=UNKNOWN");
    }
}

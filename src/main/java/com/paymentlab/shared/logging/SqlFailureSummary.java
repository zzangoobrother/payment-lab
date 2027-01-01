package com.paymentlab.shared.logging;

import java.sql.SQLException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;

/**
 * 예외 원인 체인에서 SQL 실패의 진단 정보만 뽑아 로그용 문자열로 만든다.
 * 예외 메시지에는 중복된 값(외부 거래 ID, 멱등 키 등)이 들어갈 수 있어 로그에 옮기지 않고,
 * 제약 이름·SQLState·벤더 오류 코드만 출력한다.
 * 제약 이름은 Hibernate의 {@code ConstraintViolationException}에서 얻는다. JDBC로 직접 쓴 경우처럼 그 예외가 없으면
 * 제약 위반 오류 코드(1062, 3819, 1451, 1452)에 한해 메시지에서 이름 자리만 읽는다.
 * Hibernate는 MySQL 오류 메시지의 문자열 구간에서 제약 이름을 추출하므로, 중복된 값 안에 특정 문자열이 들어 있으면
 * 그 값이 제약 이름으로 나올 수 있다. 그래서 마이그레이션에 정의된 이름과 정확히 일치할 때만 정규 이름을 출력하고,
 * 그 외에는 {@code UNKNOWN}으로 대체한다.
 */
public final class SqlFailureSummary {

    private static final int MAX_DEPTH = 32;

    /**
     * 마이그레이션(db/migration)에 정의된 제약 이름과 소속 테이블. 마이그레이션에 제약을 추가하면 여기에도 추가해야 한다.
     * SqlFailureSummaryTest의 대조 테스트는 CREATE/ALTER TABLE 뒤에 줄 머리에서 시작하는
     * {@code CONSTRAINT ...}와 {@code ADD CONSTRAINT ...}만 검사하므로, 다른 형태(CREATE UNIQUE INDEX 등)로
     * 추가한 제약은 직접 확인해야 한다.
     */
    static final Map<String, String> ALLOWED_CONSTRAINTS = Map.ofEntries(
            Map.entry("uk_orders_channel_order_ref", "orders"),
            Map.entry("chk_orders_amount", "orders"),
            Map.entry("chk_payment_amount", "payment"),
            Map.entry("fk_payment_leg_payment", "payment_leg"),
            Map.entry("uk_payment_leg_payment_method", "payment_leg"),
            Map.entry("chk_payment_leg_amount", "payment_leg"),
            Map.entry("fk_payment_attempt_leg", "payment_attempt"),
            Map.entry("uk_payment_attempt_leg_operation_no", "payment_attempt"),
            Map.entry("uk_payment_attempt_provider_request", "payment_attempt"),
            Map.entry("chk_payment_attempt_amount", "payment_attempt"),
            Map.entry("chk_payment_attempt_unknown_next_check", "payment_attempt"),
            Map.entry("fk_payment_entry_leg", "payment_entry"),
            Map.entry("fk_payment_entry_attempt", "payment_entry"),
            Map.entry("uk_payment_entry_source_ref", "payment_entry"),
            Map.entry("chk_payment_entry_amount", "payment_entry"),
            Map.entry("uk_idempotency_scope_operation_key", "idempotency_request"),
            Map.entry("fk_recovery_task_attempt", "recovery_task"),
            Map.entry("uk_recovery_task_attempt_type", "recovery_task"),
            // V15가 지운 제약이지만 V4의 정의가 대조 테스트에 잡히므로 남긴다
            Map.entry("uk_payment_entry_leg_action", "payment_entry"),
            Map.entry("chk_recovery_task_parked", "recovery_task"),
            Map.entry("uk_route_policy_version_active", "route_policy_version"),
            Map.entry("fk_route_policy_rule_version", "route_policy_rule"),
            Map.entry("uk_route_policy_rule_priority", "route_policy_rule"),
            Map.entry("uk_route_policy_rule_provider", "route_policy_rule"),
            Map.entry("chk_payment_attempt_not_sent_reason", "payment_attempt"),
            Map.entry("fk_idempotency_request_payment", "idempotency_request"),
            Map.entry("fk_orders_active_payment", "orders"),
            Map.entry("chk_point_account_amounts", "point_account"),
            Map.entry("uk_point_lot_earn_ref", "point_lot"),
            Map.entry("chk_point_lot_amounts", "point_lot"),
            Map.entry("uk_point_ledger_ref_action", "point_ledger"),
            Map.entry("chk_point_ledger_delta", "point_ledger"),
            Map.entry("uk_point_reservation_leg", "point_reservation"),
            Map.entry("fk_point_reservation_leg", "point_reservation"),
            Map.entry("chk_point_reservation_status", "point_reservation"),
            Map.entry("chk_point_reservation_amount", "point_reservation"),
            Map.entry("uk_point_reservation_lot", "point_reservation_lot"),
            Map.entry("fk_point_reservation_lot_reservation", "point_reservation_lot"),
            Map.entry("fk_point_reservation_lot_lot", "point_reservation_lot"),
            Map.entry("chk_point_reservation_lot_amount", "point_reservation_lot"),
            Map.entry("chk_settlement_job_lock_id", "settlement_job_lock"),
            Map.entry("uk_acquisition_request_request_id", "acquisition_request"),
            Map.entry("uk_acquisition_request_entry", "acquisition_request"),
            Map.entry("fk_acquisition_request_entry", "acquisition_request"),
            Map.entry("chk_acquisition_request_amount", "acquisition_request"),
            Map.entry("uk_import_file_hash", "import_file"),
            Map.entry("chk_provider_transaction_amount", "provider_transaction_record"),
            Map.entry("fk_provider_transaction_file", "provider_transaction_record"),
            Map.entry("uk_provider_transaction", "provider_transaction_record"),
            Map.entry("chk_acquisition_record_amount", "acquisition_record"),
            Map.entry("fk_acquisition_record_file", "acquisition_record"),
            Map.entry("uk_acquisition_record", "acquisition_record"),
            Map.entry("uk_reconciliation_issue", "reconciliation_issue"),
            Map.entry("chk_import_file_completeness", "import_file"),
            Map.entry("chk_payout_record_fee_amount", "payout_record"),
            Map.entry("chk_payout_record_currency", "payout_record"),
            Map.entry("fk_payout_record_file", "payout_record"),
            Map.entry("uk_payout_record_group", "payout_record"),
            Map.entry("chk_deposit_record_amount", "deposit_record"),
            Map.entry("fk_deposit_record_file", "deposit_record"),
            Map.entry("uk_deposit_record_bank_transaction", "deposit_record"),
            // V11이 지운 제약이지만 V10의 정의가 대조 테스트에 잡히므로 남긴다
            Map.entry("uk_settlement_policy_version_active", "settlement_policy_version"),
            Map.entry("fk_settlement_fee_rule_version", "settlement_fee_rule"),
            Map.entry("chk_settlement_fee_rule_rate", "settlement_fee_rule"),
            Map.entry("uk_settlement_policy_version_seq", "settlement_policy_version"),
            Map.entry("uk_settlement_run_revision", "settlement_run"),
            Map.entry("uk_settlement_run_prepared", "settlement_run"),
            Map.entry("chk_settlement_run_status", "settlement_run"),
            Map.entry("chk_settlement_run_hash", "settlement_run"),
            Map.entry("fk_settlement_run_target_run", "settlement_run_target"),
            Map.entry("uk_settlement_run_target", "settlement_run_target"),
            Map.entry("chk_settlement_run_target_reason", "settlement_run_target"),
            Map.entry("fk_settlement_item_run", "settlement_item"),
            Map.entry("uk_settlement_item_source_ref", "settlement_item"),
            Map.entry("uk_settlement_item_adjustment", "settlement_item"),
            Map.entry("chk_settlement_item_kind", "settlement_item"),
            Map.entry("fk_settlement_item_line_item", "settlement_item_line"),
            Map.entry("uk_settlement_item_line", "settlement_item_line"),
            Map.entry("uk_settlement_adjustment_ref", "settlement_adjustment"),
            Map.entry("fk_settlement_adjustment_item", "settlement_adjustment"),
            Map.entry("fk_settlement_adjustment_line", "settlement_adjustment"),
            Map.entry("chk_settlement_adjustment_amount", "settlement_adjustment"),
            Map.entry("fk_issue_closure_issue", "issue_closure"),
            Map.entry("fk_issue_closure_adjustment", "issue_closure"),
            Map.entry("chk_settlement_job_run_failure", "settlement_job_run"),
            Map.entry("chk_settlement_schedule_day_status", "settlement_schedule_day"),
            Map.entry("chk_settlement_schedule_day_attempts", "settlement_schedule_day"),
            Map.entry("fk_order_item_order", "order_item"),
            Map.entry("uk_order_item_ref", "order_item"),
            Map.entry("chk_order_item_list_amount", "order_item"),
            Map.entry("chk_order_item_product_discount", "order_item"),
            Map.entry("chk_orders_coupon_discount", "orders"),
            Map.entry("fk_payment_quote_payment", "payment_quote"),
            Map.entry("uk_payment_quote_payment", "payment_quote"),
            Map.entry("fk_payment_quote_line_quote", "payment_quote_line"),
            Map.entry("uk_payment_quote_line_ref", "payment_quote_line"),
            Map.entry("chk_payment_quote_line_amounts", "payment_quote_line"),
            Map.entry("fk_payment_cancel_payment", "payment_cancel"),
            Map.entry("fk_payment_cancel_attempt", "payment_cancel"),
            Map.entry("uk_payment_cancel_open", "payment_cancel"),
            Map.entry("uk_payment_cancel_attempt", "payment_cancel"),
            Map.entry("chk_payment_cancel_amounts", "payment_cancel"),
            Map.entry("chk_payment_cancel_status", "payment_cancel"),
            Map.entry("chk_payment_cancel_completed_at", "payment_cancel"),
            Map.entry("fk_payment_cancel_item_cancel", "payment_cancel_item"),
            Map.entry("fk_payment_cancel_item_line", "payment_cancel_item"),
            Map.entry("uk_payment_cancel_item_line", "payment_cancel_item"),
            Map.entry("uk_payment_cancel_item_completed", "payment_cancel_item"),
            Map.entry("chk_payment_cancel_item_completed", "payment_cancel_item"),
            Map.entry("chk_payment_leg_canceled_amount", "payment_leg"),
            Map.entry("fk_payment_entry_cancel", "payment_entry"),
            Map.entry("chk_payment_entry_authorize_cancel", "payment_entry"),
            Map.entry("uk_payment_entry_leg_action_cancel", "payment_entry"),
            Map.entry("fk_idempotency_request_cancel", "idempotency_request"),
            Map.entry("chk_point_reservation_lot_restored", "point_reservation_lot"),
            Map.entry("fk_point_restore_lot_cancel", "point_restore_lot"),
            Map.entry("fk_point_restore_lot_reservation_lot", "point_restore_lot"),
            Map.entry("uk_point_restore_lot", "point_restore_lot"),
            Map.entry("chk_point_restore_lot_amount", "point_restore_lot"),
            Map.entry("uk_orders_registration", "orders"),
            Map.entry("fk_outbox_event_payment", "outbox_event"),
            Map.entry("fk_outbox_event_cancel", "outbox_event"),
            Map.entry("uk_outbox_event_id", "outbox_event"),
            Map.entry("uk_outbox_event_sequence", "outbox_event"),
            Map.entry("uk_outbox_event_cancel", "outbox_event"),
            Map.entry("chk_outbox_event_type", "outbox_event"),
            Map.entry("chk_outbox_event_sequence", "outbox_event"),
            Map.entry("chk_outbox_event_cancel", "outbox_event"),
            Map.entry("chk_outbox_event_state", "outbox_event"),
            Map.entry("chk_outbox_event_sent_at", "outbox_event"),
            Map.entry("chk_settlement_schedule_state_id", "settlement_schedule_state"));

    private static final String UNKNOWN = "UNKNOWN";

    /** 중복 값이 앞에 오므로 메시지 끝에 고정한다. 값 안의 같은 모양은 끝에 닿지 않는다. */
    private static final Pattern DUPLICATE_KEY = Pattern.compile(" for key '([A-Za-z0-9_.]+)'\\z");
    private static final Pattern CHECK_VIOLATION = Pattern.compile("\\ACheck constraint '([^']+)' is violated");
    private static final Pattern FOREIGN_KEY = Pattern.compile("CONSTRAINT `([^`]+)` FOREIGN KEY");

    private SqlFailureSummary() {
    }

    /** SQL 원인이 없으면 빈 문자열, 있으면 {@code ", constraint=..., sqlState=..., errorCode=..."} 형태(로그 문자열 끝에 그대로 붙인다). */
    public static String of(Throwable error) {
        String constraint = null;
        SQLException sql = null;
        boolean hibernate = false;
        Throwable t = error;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++) {
            if (t instanceof ConstraintViolationException violation) {
                hibernate = true;
                if (constraint == null) {
                    constraint = violation.getConstraintName();
                }
            }
            if (sql == null && t instanceof SQLException e) {
                sql = e;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        // Hibernate 예외가 있으면 이름이 없더라도 메시지를 읽지 않는다
        if (!hibernate && sql != null) {
            constraint = nameInMessage(sql);
        }
        if (constraint == null && sql == null) {
            return "";
        }
        StringBuilder summary = new StringBuilder();
        if (constraint != null) {
            summary.append(", constraint=").append(canonical(constraint));
        }
        if (sql != null) {
            summary.append(", sqlState=").append(sql.getSQLState()).append(", errorCode=").append(sql.getErrorCode());
        }
        return summary.toString();
    }

    /** 제약 위반 메시지의 이름 자리. 결과는 {@link #canonical}을 거쳐야만 출력할 수 있다. */
    private static String nameInMessage(SQLException sql) {
        Pattern pattern = switch (sql.getErrorCode()) {
            case 1062 -> DUPLICATE_KEY;
            case 3819 -> CHECK_VIOLATION;
            case 1451, 1452 -> FOREIGN_KEY;
            default -> null;
        };
        if (pattern == null || sql.getMessage() == null) {
            return null;
        }
        Matcher matcher = pattern.matcher(sql.getMessage());
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 허용 목록과 정확히 일치하는 이름(또는 그 제약의 테이블 접두사 `table.`가 붙은 이름)만 정규 이름으로 돌려준다. */
    private static String canonical(String name) {
        if (ALLOWED_CONSTRAINTS.containsKey(name)) {
            return name;
        }
        int dot = name.indexOf('.');
        if (dot > 0) {
            String constraint = name.substring(dot + 1);
            if (name.substring(0, dot).equals(ALLOWED_CONSTRAINTS.get(constraint))) {
                return constraint;
            }
        }
        return UNKNOWN;
    }
}

package com.paymentlab.shared.logging;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;

/**
 * 예외 원인 체인에서 SQL 실패의 진단 정보만 뽑아 로그용 문자열로 만든다.
 * 예외 메시지에는 중복된 값(외부 거래 ID, 멱등 키 등)이 들어갈 수 있어 절대 읽지 않고,
 * 제약 이름·SQLState·벤더 오류 코드만 사용한다.
 */
public final class SqlFailureSummary {

    private static final int MAX_DEPTH = 32;

    private SqlFailureSummary() {
    }

    /** SQL 원인이 없으면 빈 문자열, 있으면 {@code ", constraint=..., sqlState=..., errorCode=..."} 형태(로그 문자열 끝에 그대로 붙인다). */
    public static String of(Throwable error) {
        String constraint = null;
        SQLException sql = null;
        Throwable t = error;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++) {
            if (constraint == null && t instanceof ConstraintViolationException violation) {
                constraint = violation.getConstraintName();
            }
            if (sql == null && t instanceof SQLException e) {
                sql = e;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        if (constraint == null && sql == null) {
            return "";
        }
        StringBuilder summary = new StringBuilder();
        if (constraint != null) {
            summary.append(", constraint=").append(constraint);
        }
        if (sql != null) {
            summary.append(", sqlState=").append(sql.getSQLState()).append(", errorCode=").append(sql.getErrorCode());
        }
        return summary.toString();
    }
}

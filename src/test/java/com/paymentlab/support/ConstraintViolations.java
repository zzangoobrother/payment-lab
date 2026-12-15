package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;

/** 예외 체인에서 JDBC 오류 코드와 위반된 제약 이름을 확인하는 테스트 도우미. */
public final class ConstraintViolations {

    public static final int MYSQL_DUPLICATE_ENTRY = 1062;
    public static final int MYSQL_FK_CHILD_ROW = 1452;

    private ConstraintViolations() {
    }

    /**
     * 체인의 JDBC 오류 코드가 errorCode이고 메시지에 제약 이름이 있음을 확인한다.
     * Hibernate 예외가 있으면 getConstraintName()이 "테이블.제약" 또는 "제약" 형태이므로 접미사로 비교한다.
     */
    public static void assertViolation(Throwable thrown, int errorCode, String constraintName) {
        SQLException sql = null;
        ConstraintViolationException hibernate = null;
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (sql == null && t instanceof SQLException e) {
                sql = e;
            }
            if (hibernate == null && t instanceof ConstraintViolationException e) {
                hibernate = e;
            }
        }
        assertThat((Object) sql).as("예외 체인의 SQLException").isNotNull();
        assertThat(sql.getErrorCode()).isEqualTo(errorCode);
        assertThat(sql.getMessage()).contains(constraintName);
        if (hibernate != null) {
            assertThat(hibernate.getConstraintName()).endsWith(constraintName);
        }
    }
}

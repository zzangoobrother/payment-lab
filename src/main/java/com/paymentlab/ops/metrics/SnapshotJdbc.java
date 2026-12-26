package com.paymentlab.ops.metrics;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 지표 집계가 쓰는 JDBC 창구. 읽기만 하며, 업무 쿼리와 다른 쿼리 제한 시간을 둔다. */
@Component
public class SnapshotJdbc {

    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private final JdbcTemplate template;

    public SnapshotJdbc(DataSource dataSource) {
        this.template = new JdbcTemplate(dataSource);
        this.template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    }

    JdbcTemplate template() {
        return template;
    }

    /** DATETIME 컬럼은 UTC다. */
    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

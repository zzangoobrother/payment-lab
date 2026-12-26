package com.paymentlab.ops.metrics;

import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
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

    /**
     * DATETIME 값부터 now까지 지난 시간(초). 값이 없으면 0이다.
     * 커밋이 now를 읽은 뒤였거나 인스턴스의 시계가 달라도 음수를 내지 않는다.
     */
    static double ageSeconds(LocalDateTime since, Instant now) {
        return since == null ? 0
                : Math.max(0, Duration.between(since.toInstant(ZoneOffset.UTC), now).toMillis()) / 1000.0;
    }

    /** 태그 없는 값 하나를 가진 게이지를 갱신한다. */
    static void set(MultiGauge gauge, Number value) {
        gauge.register(List.of(MultiGauge.Row.of(Tags.empty(), value)), true);
    }
}

package com.paymentlab.settlement.infrastructure;

import java.time.LocalDate;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 마감의 선행 조건(4c 설계 5.3)을 확인한다. 아무것도 쓰지 않는다. 마감의 준비는 확인한 것이 바뀌지 않도록 작업
 * 시작 잠금 아래에서 부르고, 후보 조회는 잠금 없이 읽기 전용 트랜잭션의 일관된 읽기로 부른다.
 */
@Repository
public class ClosePreconditionReader {

    /** 채우지 못한 조건. */
    public enum Unmet {
        /** 그 영업일의 성공한 대사가 없다. */
        NO_RECONCILE_OF_DATE,
        /** 마지막으로 성공한 대사 뒤에 시작한 청구·적재 실행이 있다. */
        JOB_AFTER_RECONCILE,
        /** 대사에 반영되지 않은 적재 파일이 있다. */
        UNRECONCILED_FILE,
        /** 대사에 반영되지 않은 정책 버전이 있다. */
        UNRECONCILED_POLICY
    }

    private final JdbcTemplate jdbcTemplate;
    private final ImportFileRepository files;
    private final FeePolicyReader feePolicies;

    public ClosePreconditionReader(JdbcTemplate jdbcTemplate, ImportFileRepository files,
            FeePolicyReader feePolicies) {
        this.jdbcTemplate = jdbcTemplate;
        this.files = files;
        this.feePolicies = feePolicies;
    }

    public Set<Unmet> unmet(LocalDate businessDate) {
        Set<Unmet> unmet = EnumSet.noneOf(Unmet.class);
        if (!exists("""
                SELECT 1 FROM settlement_job_run
                WHERE job_type = 'RECONCILE' AND status = 'SUCCEEDED' AND business_date = ?""", businessDate)) {
            unmet.add(Unmet.NO_RECONCILE_OF_DATE);
        }
        // 시각은 같은 값이 나올 수 있으므로 작업 시작 잠금 아래에서 매겨진 ID로 선후를 가린다.
        // 성공한 대사가 없으면 비교 대상이 NULL이라 걸리지 않는다
        if (exists("""
                SELECT 1 FROM settlement_job_run
                WHERE job_type IN ('SUBMIT_ACQUISITION', 'IMPORT_TRANSACTIONS', 'IMPORT_ACQUISITIONS',
                        'IMPORT_PAYOUTS', 'IMPORT_DEPOSITS')
                  AND id > (SELECT MAX(id) FROM settlement_job_run
                            WHERE job_type = 'RECONCILE' AND status = 'SUCCEEDED')""")) {
            unmet.add(Unmet.JOB_AFTER_RECONCILE);
        }
        if (!files.findLoadedUnreconciled().isEmpty()) {
            unmet.add(Unmet.UNRECONCILED_FILE);
        }
        if (!feePolicies.unreconciled().isEmpty()) {
            unmet.add(Unmet.UNRECONCILED_POLICY);
        }
        return Collections.unmodifiableSet(unmet);
    }

    private boolean exists(String select, Object... args) {
        return jdbcTemplate.queryForObject("SELECT EXISTS (" + select + ")", Boolean.class, args);
    }
}

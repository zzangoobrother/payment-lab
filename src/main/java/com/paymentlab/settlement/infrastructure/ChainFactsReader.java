package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.ChainRules;
import com.paymentlab.settlement.domain.SourceType;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 일별 체인의 단계가 끝났는지·막혔는지를 가리는 사실을 읽는다(4d 설계 5.3). 아무것도 쓰지 않는다. 실행 기록의 실패
 * 코드는 읽지 않는다.
 */
@Repository
public class ChainFactsReader {

    private final JdbcTemplate jdbcTemplate;

    public ChainFactsReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 그 결제사·영업일의 청구 작업이 한 번이라도 성공했다. 사람이 실행한 것도 센다. */
    public boolean submitSucceeded(String provider, LocalDate businessDate) {
        return exists("""
                SELECT 1 FROM settlement_job_run
                WHERE job_type = 'SUBMIT_ACQUISITION' AND status = 'SUCCEEDED' AND business_date = ?
                  AND scope = ?""", businessDate, provider);
    }

    /**
     * [from, to)에 생긴 그 결제사의 카드 원장마다 청구가 있고 그 청구가 CREATED·UNKNOWN이 아니다. 원장이 없으면
     * 참이다. 조인과 바이트 일치 조건은 CardLedgerReader.findWithoutRequest와 같다.
     */
    public boolean ledgerConfirmed(String provider, Instant from, Instant to) {
        return !exists("""
                SELECT 1 FROM payment_entry e
                JOIN payment_attempt a ON a.id = e.attempt_id
                JOIN payment_leg l ON l.id = e.leg_id
                WHERE a.provider = ? AND a.provider COLLATE utf8mb4_0900_bin = ?
                  AND e.created_at >= ? AND e.created_at < ?
                  AND NOT EXISTS (SELECT 1 FROM acquisition_request r
                                  WHERE r.payment_entry_id = e.id AND r.status NOT IN ('CREATED', 'UNKNOWN'))""",
                provider, provider, utc(from), utc(to));
    }

    /**
     * 결제사의 그 영업일이 닫혔다. 지급 예정을 내려받으면 결제사가 그 영업일 이하를 닫으므로, 파일의 상태와 상관없이
     * 내려받은 시각이 있으면 된다. 업로드만 한 파일은 근거가 아니다.
     */
    public boolean closed(String provider, LocalDate businessDate) {
        return exists("""
                SELECT 1 FROM import_file
                WHERE source_type = 'PAYOUTS' AND source = ? AND business_date >= ?
                  AND downloaded_at IS NOT NULL""", provider, businessDate);
    }

    /** 끝낼 수 없는 중단 파일(stuckLoading)은 그 출처의 적재를 모두 막으므로 영업일을 가리지 않는다. */
    public ChainRules.FileFacts fileFacts(SourceType type, String provider, LocalDate businessDate) {
        boolean loaded = exists("""
                SELECT 1 FROM import_file
                WHERE source_type = ? AND source = ? AND business_date = ? AND status = 'LOADED'""",
                type.name(), provider, businessDate);
        boolean loadedFinal = exists("""
                SELECT 1 FROM import_file
                WHERE source_type = ? AND source = ? AND business_date = ? AND status = 'LOADED'
                  AND completeness = 'FINAL'""", type.name(), provider, businessDate);
        boolean downloadedRejected = exists("""
                SELECT 1 FROM import_file
                WHERE source_type = ? AND source = ? AND business_date = ? AND status = 'REJECTED'
                  AND downloaded_at IS NOT NULL""", type.name(), provider, businessDate);
        boolean stuckLoading = exists("""
                SELECT 1 FROM import_file
                WHERE source_type = ? AND source = ? AND status = 'LOADING' AND reject_reason IS NOT NULL""",
                type.name(), provider);
        return new ChainRules.FileFacts(loaded, loadedFinal, downloadedRejected, stuckLoading);
    }

    private boolean exists(String select, Object... args) {
        return jdbcTemplate.queryForObject("SELECT EXISTS (" + select + ")", Boolean.class, args);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

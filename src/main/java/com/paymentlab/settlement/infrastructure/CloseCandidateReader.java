package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.PayoutGroupKey;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 마감의 후보 그룹을 읽는다(4c 설계 5.3). 아무것도 쓰지 않는다. */
@Repository
public class CloseCandidateReader {

    private final JdbcTemplate jdbcTemplate;

    public CloseCandidateReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 매입 영업일이 D이고 아직 어느 항목에도 없는 지급 그룹. 지급 예정이 D인 그룹과, 지급 예정이 없는데 D의
     * ACQUIRED 결과가 가리키는 그룹이다. (provider, payout_group_id)의 바이트 순이다(컬럼 정렬이 utf8mb4_0900_bin).
     */
    public List<PayoutGroupKey> candidates(LocalDate businessDate) {
        return jdbcTemplate.query("""
                SELECT c.provider, c.payout_group_id
                FROM (SELECT p.provider, p.payout_group_id
                      FROM payout_record p
                      JOIN import_file f ON f.id = p.import_file_id
                      WHERE f.status = 'LOADED' AND p.business_date = ?
                      UNION
                      SELECT r.provider, r.payout_group_id
                      FROM acquisition_record r
                      JOIN import_file f ON f.id = r.import_file_id
                      WHERE f.status = 'LOADED' AND r.status = 'ACQUIRED' AND r.payout_group_id IS NOT NULL
                        AND r.business_date = ?
                        AND NOT EXISTS (SELECT 1 FROM payout_record p
                                        JOIN import_file pf ON pf.id = p.import_file_id
                                        WHERE pf.status = 'LOADED' AND p.provider = r.provider
                                          AND p.payout_group_id = r.payout_group_id)) c
                WHERE NOT EXISTS (SELECT 1 FROM settlement_item i
                                  WHERE i.kind = 'GROUP' AND i.provider = c.provider
                                    AND i.payout_group_id = c.payout_group_id)
                ORDER BY c.provider, c.payout_group_id""",
                (rs, rowNum) -> new PayoutGroupKey(rs.getString("provider"), rs.getString("payout_group_id")),
                businessDate, businessDate);
    }
}

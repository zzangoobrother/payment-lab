package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AuthKey;
import com.paymentlab.settlement.application.CloseRules;
import com.paymentlab.settlement.application.CloseRules.AttachedIssue;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 지급 그룹에 딸린 이슈(4c 설계 5.3)를 지급·매입·승인·원천 상충 네 묶음으로 모은다. 상태는 가리지 않는다.
 * 결제 테이블은 잠금 없이 읽기만 한다.
 */
@Repository
public class GroupIssueReader {

    private static final String SELECT = "SELECT id, stage, source_ref, issue_type, status, expected_amount,"
            + " actual_amount FROM reconciliation_issue";

    private final JdbcTemplate jdbcTemplate;
    private final ProviderTransactionRecordRepository transactions;
    private final ReconcileTargetReader targetReader;

    public GroupIssueReader(JdbcTemplate jdbcTemplate, ProviderTransactionRecordRepository transactions,
            ReconcileTargetReader targetReader) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = transactions;
        this.targetReader = targetReader;
    }

    /** @return ID 순이며 중복이 없다 */
    public List<AttachedIssue> attachedTo(PayoutGroupKey key, PayoutGroupDetail detail) {
        String provider = key.provider();
        Map<Long, AttachedIssue> found = new TreeMap<>();

        String payoutRef = SourceRef.of("PAYOUT", provider, key.payoutGroupId());
        bySourceRef(IssueStage.DEPOSIT, payoutRef).stream()
                .filter(issue -> CloseRules.payoutTypes().contains(issue.type()))
                .forEach(issue -> found.put(issue.id(), issue));

        Set<String> conflictPrefixes = new LinkedHashSet<>();
        conflictPrefixes.add(conflictPrefix(SourceType.PAYOUTS, provider, key.payoutGroupId()));
        Set<Long> entryIds = new LinkedHashSet<>();
        for (Member member : detail.members()) {
            conflictPrefixes.add(conflictPrefix(SourceType.ACQUISITIONS, provider, member.externalAcquisitionId()));
            if (member.entryId() != null) {
                entryIds.add(member.entryId());
            } else {
                bySourceRef(IssueStage.ACQUISITION,
                        SourceRef.of("ACQREC", provider, member.externalAcquisitionId()))
                        .forEach(issue -> found.put(issue.id(), issue));
            }
        }
        for (long entryId : entryIds) {
            bySourceRef(IssueStage.ACQUISITION, SourceRef.of("ENTRY", entryId))
                    .forEach(issue -> found.put(issue.id(), issue));
        }
        for (AuthKey authKey : targetReader.findAuthKeys(entryIds)) {
            bySourceRef(IssueStage.AUTHORIZATION,
                    SourceRef.of(authKey.kind(), authKey.provider(), authKey.requestId()))
                    .forEach(issue -> found.put(issue.id(), issue));
            for (ProviderTransactionRecord record : transactions.findLoadedByKey(authKey.provider(), authKey.kind(),
                    authKey.requestId())) {
                conflictPrefixes.add(conflictPrefix(SourceType.TRANSACTIONS, record.provider(), record.kind(),
                        record.extTxId()));
            }
        }
        conflictPrefixes.forEach(prefix -> conflicts(prefix).forEach(issue -> found.put(issue.id(), issue)));
        return List.copyOf(found.values());
    }

    /** 상충 이슈의 source_ref는 원천 행의 유일 키 뒤에 파일과 줄 번호가 붙는다. */
    private static String conflictPrefix(SourceType type, Object... uniqueKey) {
        List<Object> parts = new ArrayList<>();
        parts.add(type.name());
        Collections.addAll(parts, uniqueKey);
        return SourceRef.of("SRC", parts.toArray()) + ":";
    }

    private List<AttachedIssue> bySourceRef(IssueStage stage, String sourceRef) {
        return jdbcTemplate.query(SELECT + " WHERE stage = ? AND source_ref = ?", GroupIssueReader::read,
                stage.name(), sourceRef);
    }

    /** 접두 안의 '%'와 '_'가 와일드카드가 되지 않도록 LIKE를 쓰지 않는다. */
    private List<AttachedIssue> conflicts(String prefix) {
        return jdbcTemplate.query(SELECT + " WHERE issue_type = ? AND LEFT(source_ref, CHAR_LENGTH(?)) = ?",
                GroupIssueReader::read, IssueType.SOURCE_CONFLICT.name(), prefix, prefix);
    }

    private static AttachedIssue read(ResultSet rs, int rowNum) throws SQLException {
        return new AttachedIssue(rs.getLong("id"), IssueStage.valueOf(rs.getString("stage")),
                rs.getString("source_ref"), IssueType.valueOf(rs.getString("issue_type")),
                IssueStatus.valueOf(rs.getString("status")), rs.getObject("expected_amount", Long.class),
                rs.getObject("actual_amount", Long.class));
    }
}

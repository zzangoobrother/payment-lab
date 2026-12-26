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
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
    private final TransactionRecordReader transactions;
    private final ReconcileTargetReader targetReader;

    public GroupIssueReader(JdbcTemplate jdbcTemplate, TransactionRecordReader transactions,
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
        bySourceRefs(IssueStage.DEPOSIT, List.of(payoutRef)).stream()
                .filter(issue -> CloseRules.payoutTypes().contains(issue.type()))
                .forEach(issue -> found.put(issue.id(), issue));

        // 이 그룹이 가진 원천 행의 유일 키. SourceRef.parts로 푼 모양이다
        Set<List<String>> conflictKeys = new LinkedHashSet<>();
        conflictKeys.add(conflictKey(SourceType.PAYOUTS, provider, key.payoutGroupId()));
        Set<Long> entryIds = new LinkedHashSet<>();
        Set<String> acquisitionRefs = new LinkedHashSet<>();
        for (Member member : detail.members()) {
            conflictKeys.add(conflictKey(SourceType.ACQUISITIONS, provider, member.externalAcquisitionId()));
            if (member.entryId() != null) {
                entryIds.add(member.entryId());
            } else {
                acquisitionRefs.add(SourceRef.of("ACQREC", provider, member.externalAcquisitionId()));
            }
        }
        entryIds.forEach(entryId -> acquisitionRefs.add(SourceRef.of("ENTRY", entryId)));
        bySourceRefs(IssueStage.ACQUISITION, acquisitionRefs).forEach(issue -> found.put(issue.id(), issue));

        List<AuthKey> authKeys = targetReader.findAuthKeys(entryIds);
        bySourceRefs(IssueStage.AUTHORIZATION, authKeys.stream()
                .map(authKey -> SourceRef.of(authKey.kind(), authKey.provider(), authKey.requestId()))
                .toList())
                .forEach(issue -> found.put(issue.id(), issue));
        conflictKeys.addAll(transactionKeys(authKeys));

        conflicts(conflictKeys).forEach(issue -> found.put(issue.id(), issue));
        return List.copyOf(found.values());
    }

    /** 승인 키들의 거래 내역 행의 유일 키. */
    private List<List<String>> transactionKeys(List<AuthKey> authKeys) {
        Map<List<String>, List<String>> requestIds = authKeys.stream().collect(Collectors.groupingBy(
                authKey -> List.of(authKey.provider(), authKey.kind()), LinkedHashMap::new,
                Collectors.mapping(AuthKey::requestId, Collectors.toList())));
        List<List<String>> keys = new ArrayList<>();
        requestIds.forEach((providerAndKind, ids) -> transactions
                .loadedByRequestIds(providerAndKind.getFirst(), providerAndKind.getLast(), ids)
                .values().forEach(rows -> rows.forEach(row -> keys.add(
                        conflictKey(SourceType.TRANSACTIONS, row.provider(), row.kind(), row.extTxId())))));
        return keys;
    }

    private static List<String> conflictKey(SourceType type, String... uniqueKey) {
        return Stream.concat(Stream.of("SRC", type.name()), Stream.of(uniqueKey)).toList();
    }

    /** 유일 키 (stage, source_ref, issue_type)를 타도록 단계마다 500개씩 읽는다. */
    private List<AttachedIssue> bySourceRefs(IssueStage stage, Collection<String> sourceRefs) {
        List<AttachedIssue> found = new ArrayList<>();
        for (List<String> batch : SqlBatches.split(sourceRefs)) {
            List<Object> args = new ArrayList<>(batch.size() + 1);
            args.add(stage.name());
            args.addAll(batch);
            found.addAll(jdbcTemplate.query(SELECT + " WHERE stage = ? AND source_ref IN ("
                    + SqlBatches.placeholders(batch.size()) + ")", GroupIssueReader::read, args.toArray()));
        }
        return found;
    }

    /**
     * 상충 이슈의 source_ref는 원천 행의 유일 키 뒤에 파일과 줄 번호가 붙는다. 키마다 찾으면 이슈 테이블을 거래
     * 수만큼 훑으므로, (원천 종류, 결제사)마다 접두의 범위로 한 번 읽고 그 키들의 것만 남긴다(5c 설계 5.4).
     */
    private List<AttachedIssue> conflicts(Set<List<String>> keys) {
        List<AttachedIssue> found = new ArrayList<>();
        // 앞 세 요소는 SRC, 원천 종류, 결제사다
        for (List<String> scope : keys.stream().map(key -> key.subList(0, 3)).distinct().toList()) {
            String from = SourceRef.of(scope.get(0), scope.get(1), scope.get(2)) + ":";
            // ';'는 ':'의 바로 다음 글자라 [from, to)가 from으로 시작하는 문자열 전부다
            String to = from.substring(0, from.length() - 1) + ";";
            jdbcTemplate.query(SELECT + " WHERE stage = ? AND source_ref >= ? AND source_ref < ? AND issue_type = ?",
                            GroupIssueReader::read, stageOf(SourceType.valueOf(scope.get(1))).name(), from, to,
                            IssueType.SOURCE_CONFLICT.name()).stream()
                    .filter(issue -> keys.contains(uniqueKeyOf(issue.sourceRef())))
                    .forEach(found::add);
        }
        return found;
    }

    /** 상충 source_ref에서 끝의 파일 ID와 줄 번호를 뺀 것. */
    private static List<String> uniqueKeyOf(String sourceRef) {
        List<String> parts = SourceRef.parts(sourceRef);
        return parts.subList(0, parts.size() - 2);
    }

    /** 적재가 그 원천의 상충 이슈를 만드는 단계. */
    private static IssueStage stageOf(SourceType type) {
        return switch (type) {
            case TRANSACTIONS -> IssueStage.AUTHORIZATION;
            case ACQUISITIONS -> IssueStage.ACQUISITION;
            case PAYOUTS, DEPOSITS -> IssueStage.DEPOSIT;
        };
    }

    private static AttachedIssue read(ResultSet rs, int rowNum) throws SQLException {
        return new AttachedIssue(rs.getLong("id"), IssueStage.valueOf(rs.getString("stage")),
                rs.getString("source_ref"), IssueType.valueOf(rs.getString("issue_type")),
                IssueStatus.valueOf(rs.getString("status")), rs.getObject("expected_amount", Long.class),
                rs.getObject("actual_amount", Long.class));
    }
}

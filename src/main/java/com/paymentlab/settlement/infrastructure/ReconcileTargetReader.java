package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AuthKey;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.ReconcileTargets;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.ImportFile;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 대사가 평가할 단위를 모은다(4a 설계 5.7 평가 대상 1~3, 4b 설계 5.8). 결제 테이블은 잠금 없이 읽기만 한다.
 * 대사는 다른 정산 작업과 동시에 돌지 않으므로 읽는 동안 원천과 청구는 바뀌지 않는다.
 */
@Repository
public class ReconcileTargetReader {

    private final JdbcTemplate jdbcTemplate;
    private final BusinessCalendar calendar;
    private final ImportFileRepository files;
    private final ProviderTransactionRecordRepository transactions;
    private final AcquisitionRecordRepository acquisitions;
    private final AcquisitionRecordReader acquisitionValues;
    private final AcquisitionRequestReader requests;
    private final ReconciliationIssueRepository issues;
    private final PayoutRecordRepository payouts;
    private final DepositRecordRepository deposits;

    public ReconcileTargetReader(JdbcTemplate jdbcTemplate, BusinessCalendar calendar, ImportFileRepository files,
            ProviderTransactionRecordRepository transactions, AcquisitionRecordRepository acquisitions,
            AcquisitionRecordReader acquisitionValues, AcquisitionRequestReader requests,
            ReconciliationIssueRepository issues, PayoutRecordRepository payouts, DepositRecordRepository deposits) {
        this.jdbcTemplate = jdbcTemplate;
        this.calendar = calendar;
        this.files = files;
        this.transactions = transactions;
        this.acquisitions = acquisitions;
        this.acquisitionValues = acquisitionValues;
        this.requests = requests;
        this.issues = issues;
        this.payouts = payouts;
        this.deposits = deposits;
    }

    /**
     * @param lastSuccessfulStart 마지막으로 성공한 대사의 시작 시각. 없으면 null이고 모든 청구의 원장을 본다
     */
    public ReconcileTargets collect(LocalDate businessDate, Instant lastSuccessfulStart) {
        return collect(businessDate, lastSuccessfulStart, null);
    }

    /**
     * @param policyEffectiveFrom 대사에 반영되지 않은 수수료 정책의 가장 이른 적용 시작일. 없으면 null
     */
    public ReconcileTargets collect(LocalDate businessDate, Instant lastSuccessfulStart,
            LocalDate policyEffectiveFrom) {
        Set<AuthKey> authKeys = new LinkedHashSet<>();
        Set<Long> entryIds = new LinkedHashSet<>(findInternalEntryIds(businessDate, lastSuccessfulStart));
        Set<Long> orphanRecordIds = new LinkedHashSet<>();
        Set<PayoutGroupKey> payoutGroups = new LinkedHashSet<>();
        Set<Long> depositIds = new LinkedHashSet<>();

        List<Long> fileIds = files.findLoadedUnreconciled().stream().map(ImportFile::id).toList();
        if (!fileIds.isEmpty()) {
            transactions.findLoadedByImportFileIds(fileIds).forEach(record -> authKeys.add(
                    new AuthKey(record.provider(), record.kind(), record.merchantRequestId())));
            List<AcquisitionRecord> results = acquisitions.findLoadedByImportFileIds(fileIds);
            Map<String, AcquisitionRequestReader.Row> matching = requests.byRequestIds(
                    results.stream().map(AcquisitionRecord::requestId).toList());
            results.forEach(result -> {
                // 대응 청구가 없어도 결제사가 지급 그룹에 넣은 결과다
                if (result.payoutGroupId() != null) {
                    payoutGroups.add(new PayoutGroupKey(result.provider(), result.payoutGroupId()));
                }
                AcquisitionRequestReader.Row request = matching.get(result.requestId());
                if (request != null && request.provider().equals(result.provider())) {
                    entryIds.add(request.paymentEntryId());
                } else {
                    orphanRecordIds.add(result.id());
                }
            });
            payouts.findLoadedByImportFileIds(fileIds).forEach(payout ->
                    payoutGroups.add(new PayoutGroupKey(payout.provider(), payout.payoutGroupId())));
            deposits.findLoadedByImportFileIds(fileIds)
                    .forEach(deposit -> addDeposit(deposit, payoutGroups, depositIds));
        }

        List<List<String>> issueUnits = issues.findReevaluatedExcluding(IssueType.SOURCE_CONFLICT).stream()
                .map(issue -> SourceRef.parts(issue.sourceRef()))
                .toList();
        Referenced referenced = readReferenced(issueUnits);
        for (List<String> parts : issueUnits) {
            addIssueUnit(parts, referenced, authKeys, entryIds, orphanRecordIds, payoutGroups, depositIds);
        }

        // 어느 길로 들어온 원장이든 그 원장의 승인 키를 함께 평가한다
        authKeys.addAll(findAuthKeys(entryIds));
        // 청구 상태가 바뀌면 순매입액이 바뀌므로 그 원장의 결과가 가리키는 지급 그룹도 함께 평가한다
        payoutGroups.addAll(findPayoutGroups(entryIds));
        if (policyEffectiveFrom != null) {
            payoutGroups.addAll(findUnclosedPayoutGroups(policyEffectiveFrom));
        }
        return new ReconcileTargets(Collections.unmodifiableSet(authKeys), Collections.unmodifiableSet(entryIds),
                Collections.unmodifiableSet(orphanRecordIds), Collections.unmodifiableSet(payoutGroups),
                Collections.unmodifiableSet(depositIds), fileIds);
    }

    /** 내부에서 온 원장: D의 원장과 청구, 청구가 없는 원장, 마지막 대사 뒤에 만들거나 바뀐 청구의 원장. */
    private List<Long> findInternalEntryIds(LocalDate businessDate, Instant lastSuccessfulStart) {
        LocalDateTime dayStart = utc(calendar.startOf(businessDate));
        LocalDateTime dayEnd = utc(calendar.endOf(businessDate));
        LocalDateTime changedSince = utc(lastSuccessfulStart == null ? Instant.EPOCH : lastSuccessfulStart);
        return jdbcTemplate.queryForList("""
                SELECT e.id FROM payment_entry e
                WHERE e.attempt_id IS NOT NULL
                  AND ((e.created_at >= ? AND e.created_at < ?)
                    OR e.id IN (SELECT r.payment_entry_id FROM acquisition_request r
                                WHERE r.business_date = ? OR r.updated_at >= ?)
                    OR (e.created_at < ?
                      AND NOT EXISTS (SELECT 1 FROM acquisition_request r WHERE r.payment_entry_id = e.id)))
                ORDER BY e.id""",
                Long.class, dayStart, dayEnd, businessDate, changedSince, dayEnd);
    }

    /**
     * 이슈가 키로 가리키는 행. 이슈마다 조회하지 않도록 먼저 모아 읽는다.
     *
     * @param results  결제사 → 외부 매입 ID → 매입 결과
     * @param requests 요청 ID → 그 결과들과 요청 ID가 같은 청구. 결제사가 같은지는 쓰는 쪽이 확인한다
     * @param deposits 계좌 참조 → 거래 ID → 입금
     */
    private record Referenced(Map<String, Map<String, AcquisitionRecordReader.Row>> results,
            Map<String, AcquisitionRequestReader.Row> requests,
            Map<String, Map<String, DepositRecord>> deposits) {
    }

    private Referenced readReferenced(List<List<String>> issueUnits) {
        Map<String, Map<String, AcquisitionRecordReader.Row>> results = new HashMap<>();
        keysOf(issueUnits, "ACQREC").forEach((provider, externalIds) -> results.put(provider,
                acquisitionValues.loadedByExternalIds(provider, externalIds)));
        Map<String, AcquisitionRequestReader.Row> matching = requests.byRequestIds(results.values().stream()
                .flatMap(byExternalId -> byExternalId.values().stream())
                .map(AcquisitionRecordReader.Row::requestId)
                .toList());
        Map<String, Map<String, DepositRecord>> found = new HashMap<>();
        keysOf(issueUnits, "DEPOSIT").forEach((bankAccountRef, transactionIds) -> found.put(bankAccountRef,
                SqlBatches.split(transactionIds).stream()
                        .flatMap(batch -> deposits.findLoadedByKeys(bankAccountRef, batch).stream())
                        .collect(Collectors.toMap(DepositRecord::bankTransactionId, Function.identity()))));
        return new Referenced(results, matching, found);
    }

    /** 접두가 prefix인 단위의 둘째 요소 → 셋째 요소들. 중복은 없고 처음 나온 순서다. */
    private static Map<String, Set<String>> keysOf(List<List<String>> issueUnits, String prefix) {
        return issueUnits.stream()
                .filter(parts -> parts.getFirst().equals(prefix))
                .collect(Collectors.groupingBy(parts -> parts.get(1),
                        Collectors.mapping(parts -> parts.get(2), Collectors.toCollection(LinkedHashSet::new))));
    }

    /** 열렸거나 수동 종결한 이슈의 source_ref가 가리키는 단위. FILE, RESERVATION은 각 재조정기가 스스로 다시 본다. */
    private static void addIssueUnit(List<String> parts, Referenced referenced, Set<AuthKey> authKeys,
            Set<Long> entryIds, Set<Long> orphanRecordIds, Set<PayoutGroupKey> payoutGroups, Set<Long> depositIds) {
        switch (parts.getFirst()) {
            case "AUTH", "CANCEL" -> authKeys.add(new AuthKey(parts.get(1), parts.getFirst(), parts.get(2)));
            case "ENTRY" -> entryIds.add(Long.valueOf(parts.get(1)));
            case "ACQREC" -> {
                AcquisitionRecordReader.Row result = referenced.results().get(parts.get(1)).get(parts.get(2));
                if (result != null) {
                    // 대응 청구가 생겼어도 ACQREC 이슈를 해소하는지는 매입 대사가 판정한다
                    orphanRecordIds.add(result.id());
                    AcquisitionRequestReader.Row request = referenced.requests().get(result.requestId());
                    if (request != null && request.provider().equals(result.provider())) {
                        entryIds.add(request.paymentEntryId());
                    }
                }
            }
            case "PAYOUT" -> payoutGroups.add(new PayoutGroupKey(parts.get(1), parts.get(2)));
            case "DEPOSIT" -> {
                DepositRecord deposit = referenced.deposits().get(parts.get(1)).get(parts.get(2));
                if (deposit != null) {
                    addDeposit(deposit, payoutGroups, depositIds);
                }
            }
            default -> {
            }
        }
    }

    /** 입금 단위와, payout_ref를 읽을 수 있으면 그것이 가리키는 지급 그룹. */
    private static void addDeposit(DepositRecord deposit, Set<PayoutGroupKey> payoutGroups, Set<Long> depositIds) {
        depositIds.add(deposit.id());
        PayoutRef.parse(deposit.payoutRef())
                .ifPresent(ref -> payoutGroups.add(new PayoutGroupKey(ref.provider(), ref.payoutGroupId())));
    }

    /** 원장들의 청구와 결제사·requestId가 같은 적재된 ACQUIRED 결과 전부의 지급 그룹. 결제사, 그룹 ID의 바이트 순이다. */
    private List<PayoutGroupKey> findPayoutGroups(Set<Long> entryIds) {
        Set<PayoutGroupKey> groups = new HashSet<>();
        for (List<Long> batch : SqlBatches.split(entryIds)) {
            // 인덱스와 조인 순서를 정하는 까닭은 SqlBatches를 본다
            groups.addAll(jdbcTemplate.query("""
                    SELECT DISTINCT STRAIGHT_JOIN r.provider, r.payout_group_id
                    FROM acquisition_request q FORCE INDEX (uk_acquisition_request_entry)
                    JOIN acquisition_record r FORCE INDEX (idx_acquisition_record_request)
                        ON r.provider = q.provider AND r.request_id = q.request_id
                    JOIN import_file f ON f.id = r.import_file_id
                    WHERE q.payment_entry_id IN (%s)
                      AND f.status = 'LOADED' AND r.status = 'ACQUIRED' AND r.payout_group_id IS NOT NULL"""
                    .formatted(SqlBatches.placeholders(batch.size())),
                    (rs, rowNum) -> new PayoutGroupKey(rs.getString("provider"), rs.getString("payout_group_id")),
                    batch.toArray()));
        }
        // 두 컬럼의 정렬(utf8mb4_0900_bin)과 같은 순서다
        return groups.stream()
                .sorted(Comparator.comparing(PayoutGroupKey::provider, ReconcileTargetReader::compareBytes)
                        .thenComparing(PayoutGroupKey::payoutGroupId, ReconcileTargetReader::compareBytes))
                .toList();
    }

    private static int compareBytes(String left, String right) {
        return Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    /** 매입 영업일이 from 이후인 적재된 지급 예정 가운데 확정(CLOSED)한 회차에 없는 그룹(4c 설계 5.5). */
    private List<PayoutGroupKey> findUnclosedPayoutGroups(LocalDate from) {
        return jdbcTemplate.query("""
                SELECT p.provider, p.payout_group_id
                FROM payout_record p
                JOIN import_file f ON f.id = p.import_file_id
                WHERE f.status = 'LOADED' AND p.business_date >= ?
                  AND NOT EXISTS (SELECT 1 FROM settlement_item i
                                  JOIN settlement_run s ON s.id = i.run_id
                                  WHERE s.status = 'CLOSED' AND i.kind = 'GROUP'
                                    AND i.provider = p.provider AND i.payout_group_id = p.payout_group_id)
                ORDER BY p.provider, p.payout_group_id""",
                (rs, rowNum) -> new PayoutGroupKey(rs.getString("provider"), rs.getString("payout_group_id")),
                from);
    }

    /** 원장들의 승인 키. 마감의 딸린 이슈({@link GroupIssueReader})도 같은 키를 봐야 하므로 함께 쓴다. */
    List<AuthKey> findAuthKeys(Set<Long> entryIds) {
        List<AuthKey> keys = new ArrayList<>();
        // 받은 순서는 원장 ID 순이 아닐 수 있다. 전체를 정렬한 뒤 나눠야 결과가 원장 ID 순이 된다
        for (List<Long> batch : SqlBatches.split(entryIds.stream().sorted().toList())) {
            keys.addAll(jdbcTemplate.query("""
                    SELECT STRAIGHT_JOIN e.action, a.provider, a.merchant_request_id
                    FROM payment_entry e FORCE INDEX (PRIMARY)
                    JOIN payment_attempt a FORCE INDEX (PRIMARY) ON a.id = e.attempt_id
                    WHERE e.id IN (%s)
                    ORDER BY e.id""".formatted(SqlBatches.placeholders(batch.size())),
                    (rs, rowNum) -> new AuthKey(rs.getString("provider"), kindOf(rs.getString("action")),
                            rs.getString("merchant_request_id")),
                    batch.toArray()));
        }
        return keys;
    }

    private static String kindOf(String action) {
        return switch (action) {
            case "AUTHORIZE" -> "AUTH";
            case "CANCEL" -> "CANCEL";
            default -> throw new IllegalStateException("알 수 없는 원장 종류: " + action);
        };
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

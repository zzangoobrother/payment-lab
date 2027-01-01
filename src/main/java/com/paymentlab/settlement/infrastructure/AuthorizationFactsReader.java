package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AuthKey;
import com.paymentlab.settlement.application.AuthorizationFacts;
import com.paymentlab.settlement.application.AuthorizationFacts.ExternalTx;
import com.paymentlab.settlement.application.AuthorizationFacts.InternalAttempt;
import com.paymentlab.settlement.application.ReconcileScope;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.shared.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 승인 대사 단위의 입력을 읽는다. 결제 테이블은 잠금 없이 읽기만 한다. */
@Repository
public class AuthorizationFactsReader {

    private final JdbcTemplate jdbcTemplate;
    private final BusinessCalendar calendar;
    private final TransactionRecordReader transactions;
    private final ImportFileRepository files;
    private final SettlementProperties properties;

    public AuthorizationFactsReader(JdbcTemplate jdbcTemplate, BusinessCalendar calendar,
            TransactionRecordReader transactions, ImportFileRepository files, SettlementProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.calendar = calendar;
        this.transactions = transactions;
        this.files = files;
        this.properties = properties;
    }

    /** (결제사, 영업일)의 거래 내역 파일이 적재됐는지를 한 번만 읽어 다시 쓴다. 대사 실행 사이에 남기지 않는다. */
    public static class LoadedTransactionDates {

        private record ProviderDate(String provider, LocalDate date) {
        }

        private final ImportFileRepository files;
        private final Map<ProviderDate, Boolean> loaded = new HashMap<>();

        private LoadedTransactionDates(ImportFileRepository files) {
            this.files = files;
        }

        public boolean isLoaded(String provider, LocalDate date) {
            return loaded.computeIfAbsent(new ProviderDate(provider, date),
                    key -> files.findFirstLoadedId(SourceType.TRANSACTIONS, provider, date).isPresent());
        }
    }

    public LoadedTransactionDates loadedTransactionDates() {
        return new LoadedTransactionDates(files);
    }

    /** 키 → 입력. 요청한 순서다. 거래 내역과 시도는 (결제사, 종류) 조합마다 한 번씩 읽는다. */
    public Map<AuthKey, AuthorizationFacts> readAll(Collection<AuthKey> keys, ReconcileScope scope,
            LoadedTransactionDates loadedDates) {
        Map<ProviderKind, List<String>> requestIds = keys.stream().distinct().collect(Collectors.groupingBy(
                key -> new ProviderKind(key.provider(), key.kind()), LinkedHashMap::new,
                Collectors.mapping(AuthKey::requestId, Collectors.toList())));
        Map<AuthKey, List<ExternalTx>> external = new HashMap<>();
        requestIds.forEach((group, ids) -> transactions.loadedByRequestIds(group.provider(), group.kind(), ids)
                .forEach((requestId, rows) -> external.put(new AuthKey(group.provider(), group.kind(), requestId),
                        rows.stream()
                                .map(row -> new ExternalTx(row.id(), row.extTxId(), row.amount(),
                                        row.originalExtTxId(), row.businessDate()))
                                .toList())));
        Map<AuthKey, InternalAttempt> attempts = new HashMap<>();
        requestIds.forEach((group, ids) -> findAttempts(group, ids, attempts));

        Map<AuthKey, AuthorizationFacts> facts = new LinkedHashMap<>();
        for (AuthKey key : keys) {
            InternalAttempt attempt = attempts.get(key);
            facts.put(key, new AuthorizationFacts(key, external.getOrDefault(key, List.of()), attempt,
                    missingFileDates(key.provider(), attempt, loadedDates), scope.today(),
                    properties.pendingDueDays()));
        }
        return facts;
    }

    private record ProviderKind(String provider, String kind) {
    }

    /**
     * 요청 ID가 같아도 종류(operation)가 다른 시도는 이 키의 시도가 아니다.
     * 결제사 이름은 바이트까지 같아야 한다(payment_attempt.provider는 대소문자를 무시한다).
     * 비교할 내부 금액은 확정 원장의 금액이고, 원장이 없을 때만 시도의 금액이다.
     */
    private void findAttempts(ProviderKind group, List<String> requestIds, Map<AuthKey, InternalAttempt> attempts) {
        String operation = operationOf(group.kind());
        // 인덱스와 조인 순서를 정하는 까닭은 SqlBatches를 본다
        for (List<String> batch : SqlBatches.split(requestIds)) {
            List<Object> args = new ArrayList<>(batch.size() + 3);
            args.add(group.provider());
            args.add(group.provider());
            args.add(operation);
            args.addAll(batch);
            jdbcTemplate.query("""
                    SELECT STRAIGHT_JOIN a.merchant_request_id, l.payment_id, a.status, COALESCE(e.amount, a.amount) AS amount,
                           a.ext_tx_id, a.created_at, e.id AS entry_id,
                           e.created_at AS entry_created_at, auth_attempt.ext_tx_id AS authorization_ext_tx_id
                    FROM payment_attempt a FORCE INDEX (uk_payment_attempt_provider_request)
                    JOIN payment_leg l FORCE INDEX (PRIMARY) ON l.id = a.leg_id
                    LEFT JOIN payment_entry e FORCE INDEX (fk_payment_entry_attempt) ON e.attempt_id = a.id
                    LEFT JOIN payment_entry auth FORCE INDEX (uk_payment_entry_leg_action_cancel)
                        ON auth.leg_id = a.leg_id AND auth.action = 'AUTHORIZE' AND auth.cancel_key = 0
                    LEFT JOIN payment_attempt auth_attempt FORCE INDEX (PRIMARY) ON auth_attempt.id = auth.attempt_id
                    WHERE a.provider = ? AND a.provider COLLATE utf8mb4_0900_bin = ?
                      AND a.operation = ? AND a.merchant_request_id IN (%s)"""
                    .formatted(SqlBatches.placeholders(batch.size())), rs -> {
                        attempts.putIfAbsent(new AuthKey(group.provider(), group.kind(),
                                rs.getString("merchant_request_id")), mapAttempt(rs));
                    }, args.toArray());
        }
    }

    /** 시도를 만든 영업일부터 원장 영업일까지 중 거래 내역 파일이 적재되지 않은 날. */
    private static List<LocalDate> missingFileDates(String provider, InternalAttempt attempt,
            LoadedTransactionDates loadedDates) {
        if (attempt == null || !attempt.hasEntry()) {
            return List.of();
        }
        return attempt.attemptDate().datesUntil(attempt.entryDate().plusDays(1))
                .filter(date -> !loadedDates.isLoaded(provider, date))
                .toList();
    }

    private InternalAttempt mapAttempt(ResultSet rs) throws SQLException {
        Long entryId = rs.getObject("entry_id", Long.class);
        return new InternalAttempt(rs.getLong("payment_id"), rs.getString("status"),
                Money.won(rs.getLong("amount")), rs.getString("ext_tx_id"), rs.getString("authorization_ext_tx_id"),
                entryId, dateOf(rs, "created_at"), entryId == null ? null : dateOf(rs, "entry_created_at"));
    }

    private LocalDate dateOf(ResultSet rs, String column) throws SQLException {
        return calendar.dateOf(rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private static String operationOf(String kind) {
        return switch (kind) {
            case "AUTH" -> "AUTHORIZE";
            case "CANCEL" -> "CANCEL";
            default -> throw new IllegalStateException("알 수 없는 승인 대사 종류: " + kind);
        };
    }
}

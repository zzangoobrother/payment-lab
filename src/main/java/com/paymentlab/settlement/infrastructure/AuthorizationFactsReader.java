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
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 승인 대사 단위 하나의 입력을 읽는다. 결제 테이블은 잠금 없이 읽기만 한다. */
@Repository
public class AuthorizationFactsReader {

    private final JdbcTemplate jdbcTemplate;
    private final BusinessCalendar calendar;
    private final ProviderTransactionRecordRepository transactions;
    private final ImportFileRepository files;
    private final SettlementProperties properties;

    public AuthorizationFactsReader(JdbcTemplate jdbcTemplate, BusinessCalendar calendar,
            ProviderTransactionRecordRepository transactions, ImportFileRepository files,
            SettlementProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.calendar = calendar;
        this.transactions = transactions;
        this.files = files;
        this.properties = properties;
    }

    public AuthorizationFacts read(AuthKey key, ReconcileScope scope) {
        List<ExternalTx> external = transactions.findLoadedByKey(key.provider(), key.kind(), key.requestId())
                .stream()
                .map(record -> new ExternalTx(record.id(), record.extTxId(), record.amount(),
                        record.originalExtTxId(), record.businessDate()))
                .toList();
        InternalAttempt attempt = findAttempt(key);
        return new AuthorizationFacts(key, external, attempt, missingFileDates(key.provider(), attempt),
                scope.today(), properties.pendingDueDays());
    }

    /**
     * 요청 ID가 같아도 종류(operation)가 다른 시도는 이 키의 시도가 아니다.
     * 결제사 이름은 바이트까지 같아야 한다(payment_attempt.provider는 대소문자를 무시한다).
     * 비교할 내부 금액은 확정 원장의 금액이고, 원장이 없을 때만 시도의 금액이다.
     */
    private InternalAttempt findAttempt(AuthKey key) {
        return jdbcTemplate.query("""
                SELECT l.payment_id, a.status, COALESCE(e.amount, a.amount) AS amount, a.ext_tx_id,
                       a.created_at, e.id AS entry_id,
                       e.created_at AS entry_created_at, auth_attempt.ext_tx_id AS authorization_ext_tx_id
                FROM payment_attempt a
                JOIN payment_leg l ON l.id = a.leg_id
                LEFT JOIN payment_entry e ON e.attempt_id = a.id
                LEFT JOIN payment_entry auth ON auth.leg_id = a.leg_id AND auth.action = 'AUTHORIZE'
                LEFT JOIN payment_attempt auth_attempt ON auth_attempt.id = auth.attempt_id
                WHERE a.provider = ? AND a.provider COLLATE utf8mb4_0900_bin = ?
                  AND a.operation = ? AND a.merchant_request_id = ?""",
                this::mapAttempt, key.provider(), key.provider(), operationOf(key.kind()), key.requestId())
                .stream().findFirst().orElse(null);
    }

    /** 시도를 만든 영업일부터 원장 영업일까지 중 거래 내역 파일이 적재되지 않은 날. */
    private List<LocalDate> missingFileDates(String provider, InternalAttempt attempt) {
        if (attempt == null || !attempt.hasEntry()) {
            return List.of();
        }
        return attempt.attemptDate().datesUntil(attempt.entryDate().plusDays(1))
                .filter(date -> files.findFirstLoadedId(SourceType.TRANSACTIONS, provider, date).isEmpty())
                .toList();
    }

    private InternalAttempt mapAttempt(ResultSet rs, int rowNum) throws SQLException {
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

package com.mockpg;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 영업일 단위의 거래 내역·매입 결과 파일 내보내기. 기록을 읽기만 하며, 같은 기록이면 항상 같은 바이트를 준다.
 */
@RestController
@RequestMapping("/v1/settlement-files")
public class SettlementFileController {

    private static final String CONTENT_TYPE = "text/csv;charset=UTF-8";
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /** 매입 결과의 거절 코드. 결과 거절은 REJECT 장애로만 생긴다. */
    private static final String TEST_REJECT = "TEST_REJECT";

    private static final List<String> TRANSACTION_COLUMNS = List.of(
            "kind", "extTxId", "merchantRequestId", "originalExtTxId", "amount", "occurredAt");
    private static final List<String> ACQUISITION_COLUMNS = List.of(
            "externalAcquisitionId", "requestId", "kind", "amount", "status", "rejectCode", "acquiredAt",
            "acquisitionDate");

    private record Transaction(String kind, String extTxId, String merchantRequestId, String originalExtTxId,
            long amount, Instant occurredAt) {
    }

    private final JdbcTemplate jdbc;
    private final MockClock clock;
    private final MockBusinessDays businessDays;
    private final String providerId;

    public SettlementFileController(JdbcTemplate jdbc, MockClock clock, MockBusinessDays businessDays,
            @Value("${mockpg.provider-id:A}") String providerId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.businessDays = businessDays;
        this.providerId = providerId;
    }

    @GetMapping("/{type}")
    public ResponseEntity<?> export(@PathVariable String type,
            @RequestParam(required = false) String businessDate) {
        boolean transactions = "transactions".equals(type);
        if (!transactions && !"acquisitions".equals(type)) {
            return ResponseEntity.notFound().build();
        }
        LocalDate date = date(businessDate);
        if (date == null) {
            return ResponseEntity.badRequest().build();
        }
        // 끝나지 않은 영업일의 파일은 나중에 바뀌므로 주지 않는다
        if (!date.isBefore(businessDays.dateOf(clock.now()))) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "BUSINESS_DATE_NOT_ENDED"));
        }
        byte[] file = transactions
                ? SettlementCsv.write("TRANSACTIONS", providerId, date, TRANSACTION_COLUMNS, transactionLines(date))
                : SettlementCsv.write("ACQUISITIONS", providerId, date, ACQUISITION_COLUMNS, acquisitionLines(date));
        return ResponseEntity.ok().header("Content-Type", CONTENT_TYPE).body(file);
    }

    /** 승인은 판정 시각, 취소는 확정 시각이 영업일에 속하는 성공 기록이다. */
    private List<SettlementCsv.Line> transactionLines(LocalDate date) {
        LocalDateTime from = utc(businessDays.startOf(date));
        LocalDateTime to = utc(businessDays.endOf(date));
        List<Transaction> rows = new ArrayList<>(jdbc.query("""
                SELECT ext_tx_id, request_id, amount, created_at FROM mock_authorization
                WHERE status = 'APPROVED' AND created_at >= ? AND created_at < ?
                """, (rs, i) -> new Transaction("AUTH", rs.getString("ext_tx_id"), rs.getString("request_id"), null,
                        rs.getLong("amount"), instant(rs, "created_at")), from, to));
        rows.addAll(jdbc.query("""
                SELECT cancel_ext_tx_id, cancel_request_id, original_ext_tx_id, amount, updated_at
                FROM mock_cancellation
                WHERE status = 'CANCELED' AND updated_at >= ? AND updated_at < ?
                """, (rs, i) -> new Transaction("CANCEL", rs.getString("cancel_ext_tx_id"),
                        rs.getString("cancel_request_id"), rs.getString("original_ext_tx_id"), rs.getLong("amount"),
                        instant(rs, "updated_at")), from, to));
        rows.sort(Comparator.comparing(Transaction::occurredAt).thenComparing(Transaction::extTxId));
        return rows.stream()
                .map(row -> new SettlementCsv.Line(row.amount(), Arrays.asList(row.kind(), row.extTxId(),
                        row.merchantRequestId(), row.originalExtTxId(), Long.toString(row.amount()),
                        row.occurredAt().toString())))
                .toList();
    }

    private List<SettlementCsv.Line> acquisitionLines(LocalDate date) {
        return jdbc.query("""
                SELECT external_acquisition_id, request_id, kind, amount, result_status, accepted_at, acquisition_date
                FROM mock_acquisition
                WHERE acquisition_date = ? AND result_status IN ('ACQUIRED', 'REJECTED')
                ORDER BY external_acquisition_id
                """, (rs, i) -> {
            long amount = rs.getLong("amount");
            String status = rs.getString("result_status");
            return new SettlementCsv.Line(amount, Arrays.asList(rs.getString("external_acquisition_id"),
                    rs.getString("request_id"), rs.getString("kind"), Long.toString(amount), status,
                    AcquisitionStore.REJECTED.equals(status) ? TEST_REJECT : null,
                    instant(rs, "accepted_at").toString(),
                    rs.getObject("acquisition_date", LocalDate.class).toString()));
        }, date);
    }

    /** 형식이 맞지 않으면 null이다. */
    private static LocalDate date(String value) {
        if (value == null || !DATE.matcher(value).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException e) {
            return null;
        }
    }

    // JVM 기본 시간대를 거치지 않도록 UTC LocalDateTime으로 바인딩하고 읽는다
    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}

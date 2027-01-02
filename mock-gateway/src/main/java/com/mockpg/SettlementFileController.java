package com.mockpg;

import jakarta.servlet.http.HttpServletResponse;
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
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 영업일 단위의 거래 내역·매입 결과·지급 예정 파일 내보내기. 같은 기록이면 항상 같은 바이트를 준다.
 * 지급 예정 파일을 내보내면 그 영업일 이하가 닫힌다(상태를 바꾸는 GET). 그래서 HEAD는 405로 막고 응답은 캐시하지 않는다.
 */
@RestController
@RequestMapping("/v1/settlement-files")
public class SettlementFileController {

    private static final Set<String> TYPES = Set.of("transactions", "acquisitions", "payouts");
    private static final String CONTENT_TYPE = "text/csv;charset=UTF-8";
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /** 매입 결과의 거절 코드. 결과 거절은 REJECT 장애로만 생긴다. */
    private static final String TEST_REJECT = "TEST_REJECT";

    private static final List<String> TRANSACTION_COLUMNS = List.of(
            "kind", "extTxId", "merchantRequestId", "originalExtTxId", "amount", "occurredAt");
    private static final List<String> ACQUISITION_COLUMNS = List.of(
            "externalAcquisitionId", "requestId", "kind", "originalExtTxId", "amount", "status", "rejectCode",
            "acquiredAt", "acquisitionDate", "payoutGroupId");
    private static final List<String> PAYOUT_COLUMNS = List.of(
            "payoutGroupId", "merchantId", "expectedDate", "netAmount", "feeAmount", "currency", "status");

    private record Transaction(String kind, String extTxId, String merchantRequestId, String originalExtTxId,
            long amount, Instant occurredAt) {
    }

    private final JdbcTemplate jdbc;
    private final MockClock clock;
    private final MockBusinessDays businessDays;
    private final PayoutStore payouts;
    private final String providerId;

    public SettlementFileController(JdbcTemplate jdbc, MockClock clock, MockBusinessDays businessDays,
            PayoutStore payouts, @Value("${mockpg.provider-id:A}") String providerId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.businessDays = businessDays;
        this.payouts = payouts;
        this.providerId = providerId;
    }

    @GetMapping("/{type}")
    public ResponseEntity<?> export(@PathVariable("type") String type,
            @RequestParam(name = "businessDate", required = false) String businessDate,
            HttpServletResponse response) {
        // 오류 응답까지 모두 캐시하지 않는다
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!TYPES.contains(type)) {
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
        byte[] file = switch (type) {
            case "transactions" -> SettlementCsv.write("TRANSACTIONS", providerId, date, "FINAL",
                    TRANSACTION_COLUMNS, transactionLines(date));
            case "acquisitions" -> {
                // 닫힘을 행보다 먼저 읽는다. 순서가 반대면 닫히기 직전의 행 집합에 FINAL이 붙을 수 있다
                LocalDate closedThrough = payouts.closedThrough();
                String completeness = closedThrough != null && !closedThrough.isBefore(date) ? "FINAL" : "PARTIAL";
                yield SettlementCsv.write("ACQUISITIONS", providerId, date, completeness, ACQUISITION_COLUMNS,
                        acquisitionLines(date));
            }
            default -> {
                // 닫은 뒤에 만들므로 항상 최종본이다
                payouts.close(date);
                yield SettlementCsv.write("PAYOUTS", providerId, date, "FINAL", PAYOUT_COLUMNS, payoutLines(date));
            }
        };
        return ResponseEntity.ok().header("Content-Type", CONTENT_TYPE).body(file);
    }

    /** HEAD가 GET 경로로 들어가 영업일을 닫지 못하게 막는다. */
    @RequestMapping(value = "/{type}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> rejectHead() {
        // 405는 기본 캐시 가능 상태 코드라 GET과 같이 캐시를 막는다
        return ResponseEntity.status(405)
                .header(HttpHeaders.ALLOW, HttpMethod.GET.name())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    /** 합계가 long을 넘는 파일은 만들 수 없다. */
    @ExceptionHandler(ArithmeticException.class)
    public ResponseEntity<Void> handleOverflow() {
        return ResponseEntity.internalServerError().build();
    }

    private List<SettlementCsv.Line> payoutLines(LocalDate date) {
        return payouts.closedGroups(date).stream()
                .map(group -> new SettlementCsv.Line(group.netAmount(), List.of(group.payoutGroupId(),
                        group.merchantId(), group.expectedDate().toString(), Long.toString(group.netAmount()),
                        Long.toString(group.feeAmount()), "KRW", "SCHEDULED")))
                .toList();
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
                SELECT external_acquisition_id, request_id, kind, original_ext_tx_id, amount, result_status,
                    accepted_at, acquisition_date, payout_group_id
                FROM mock_acquisition
                WHERE acquisition_date = ? AND result_status IN ('ACQUIRED', 'REJECTED')
                ORDER BY external_acquisition_id
                """, (rs, i) -> {
            long amount = rs.getLong("amount");
            String status = rs.getString("result_status");
            return new SettlementCsv.Line(amount, Arrays.asList(rs.getString("external_acquisition_id"),
                    rs.getString("request_id"), rs.getString("kind"), rs.getString("original_ext_tx_id"),
                    Long.toString(amount), status,
                    AcquisitionStore.REJECTED.equals(status) ? TEST_REJECT : null,
                    instant(rs, "accepted_at").toString(),
                    rs.getObject("acquisition_date", LocalDate.class).toString(),
                    // 그룹 ID는 ACQUIRED 접수에만 저장돼 있어 REJECTED 행은 빈 칸이다
                    rs.getString("payout_group_id")));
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

package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.ParsedSourceFile.AcquisitionRow;
import com.paymentlab.settlement.application.ParsedSourceFile.TransactionRow;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.SourceType;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 원천 파일(UTF-8 CSV)의 형식과 영업일을 전부 검증해 행 목록으로 돌려준다(설계 5.5).
 * 하나라도 어긋나면 파일 전체를 거부하며, 사유가 여럿이면 파일 앞에서부터 먼저 만난 것을 쓴다.
 */
@Component
public class SourceFileParser {

    private static final List<String> TRANSACTION_COLUMNS = List.of(
            "kind", "extTxId", "merchantRequestId", "originalExtTxId", "amount", "occurredAt");
    private static final List<String> ACQUISITION_COLUMNS = List.of(
            "externalAcquisitionId", "requestId", "kind", "originalExtTxId", "amount", "status", "rejectCode",
            "acquiredAt", "acquisitionDate", "payoutGroupId");

    private static final int MAX_ID_LENGTH = 64;
    private static final Pattern AMOUNT = Pattern.compile("[1-9][0-9]*");
    private static final Pattern TRAILER_NUMBER = Pattern.compile("0|[1-9][0-9]*");
    /** 시는 00~23, 분·초는 00~59만 받는다. 24:00:00과 윤초 표기는 다른 시각으로 바뀌어 해석되므로 거부한다. */
    private static final Pattern UTC_TIME = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T([01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d(\\.\\d{1,9})?Z");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** 이보다 이른 시각은 저장할 때 달력 변환(율리우스력)으로 값이 바뀐다. */
    private static final Instant EARLIEST_STORABLE_TIME = Instant.parse("1582-10-15T00:00:00Z");
    /** DATETIME에 저장할 수 있는 시각의 끝(포함하지 않음). */
    private static final Instant STORABLE_TIME_END = Instant.parse("+10000-01-01T00:00:00Z");

    private final BusinessCalendar calendar;

    public SourceFileParser(BusinessCalendar calendar) {
        this.calendar = calendar;
    }

    public ParsedSourceFile parse(SourceType type, String source, LocalDate businessDate, byte[] content) {
        CsvReader reader = new CsvReader(decode(content));
        Completeness completeness = completeness(required(reader.next()).fields(), type, source, businessDate);
        List<String> columns = type == SourceType.TRANSACTIONS ? TRANSACTION_COLUMNS : ACQUISITION_COLUMNS;
        if (!required(reader.next()).fields().equals(columns)) {
            throw rejected(RejectReason.COLUMN_MISMATCH);
        }

        List<TransactionRow> transactions = new ArrayList<>();
        List<AcquisitionRow> acquisitions = new ArrayList<>();
        long amountSum = 0;
        while (true) {
            CsvRow row = required(reader.next());
            List<String> fields = row.fields();
            // 매입 결과 ID가 우연히 TRAILER인 데이터 행은 컬럼 수로 가린다
            if (fields.size() != columns.size()) {
                if (!"TRAILER".equals(fields.getFirst())) {
                    throw rejected(RejectReason.MALFORMED_ROW);
                }
                checkTrailer(fields, transactions.size() + acquisitions.size(), amountSum);
                break;
            }
            long amount;
            if (type == SourceType.TRANSACTIONS) {
                TransactionRow transaction = transaction(row, businessDate);
                transactions.add(transaction);
                amount = transaction.amount();
            } else {
                AcquisitionRow acquisition = acquisition(row, businessDate);
                acquisitions.add(acquisition);
                amount = acquisition.amount();
            }
            try {
                amountSum = Math.addExact(amountSum, amount);
            } catch (ArithmeticException e) {
                // long을 넘는 합은 어떤 꼬리행과도 맞을 수 없다
                throw rejected(RejectReason.AMOUNT_SUM_MISMATCH);
            }
        }
        if (reader.hasNext()) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        return new ParsedSourceFile(type, source, businessDate, completeness, List.copyOf(transactions),
                List.copyOf(acquisitions));
    }

    /** 머리행은 항목 다섯 개다. PARTIAL은 매입 결과만 될 수 있다(설계 5.4). */
    private static Completeness completeness(List<String> header, SourceType type, String source,
            LocalDate businessDate) {
        List<String> expected = List.of("HEADER", type.name(), source, businessDate.toString());
        if (header.size() != expected.size() + 1 || !header.subList(0, expected.size()).equals(expected)) {
            throw rejected(RejectReason.HEADER_MISMATCH);
        }
        return switch (header.getLast()) {
            case "FINAL" -> Completeness.FINAL;
            case "PARTIAL" -> {
                if (type != SourceType.ACQUISITIONS) {
                    throw rejected(RejectReason.HEADER_MISMATCH);
                }
                yield Completeness.PARTIAL;
            }
            default -> throw rejected(RejectReason.HEADER_MISMATCH);
        };
    }

    private TransactionRow transaction(CsvRow row, LocalDate businessDate) {
        List<String> fields = row.fields();
        String kind = oneOf(fields.get(0), "AUTH", "CANCEL");
        String extTxId = id(fields.get(1));
        String merchantRequestId = id(fields.get(2));
        String originalExtTxId = presentOnlyIf(kind.equals("CANCEL"), fields.get(3));
        long amount = number(fields.get(4), AMOUNT);
        Instant occurredAt = time(fields.get(5));
        if (occurredAt.isBefore(calendar.startOf(businessDate))
                || !occurredAt.isBefore(calendar.endOf(businessDate))) {
            throw rejected(RejectReason.ROW_OUT_OF_BUSINESS_DATE);
        }
        return new TransactionRow(row.lineNo(), kind, extTxId, merchantRequestId, originalExtTxId, amount,
                occurredAt);
    }

    private AcquisitionRow acquisition(CsvRow row, LocalDate businessDate) {
        List<String> fields = row.fields();
        String externalAcquisitionId = id(fields.get(0));
        String requestId = id(fields.get(1));
        String kind = oneOf(fields.get(2), "PURCHASE", "REFUND");
        String originalExtTxId = id(fields.get(3));
        long amount = number(fields.get(4), AMOUNT);
        String status = oneOf(fields.get(5), "ACQUIRED", "REJECTED");
        String rejectCode = presentOnlyIf(status.equals("REJECTED"), fields.get(6));
        Instant acquiredAt = time(fields.get(7));
        LocalDate acquisitionDate = date(fields.get(8));
        if (!acquisitionDate.equals(businessDate)) {
            throw rejected(RejectReason.ROW_OUT_OF_BUSINESS_DATE);
        }
        String payoutGroupId = presentOnlyIf(status.equals("ACQUIRED"), fields.get(9));
        return new AcquisitionRow(row.lineNo(), externalAcquisitionId, requestId, kind, originalExtTxId, amount,
                status, rejectCode, acquiredAt, acquisitionDate, payoutGroupId);
    }

    private static void checkTrailer(List<String> fields, int rowCount, long amountSum) {
        if (fields.size() != 3) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        long declaredCount = number(fields.get(1), TRAILER_NUMBER);
        long declaredSum = number(fields.get(2), TRAILER_NUMBER);
        if (declaredCount != rowCount) {
            throw rejected(RejectReason.ROW_COUNT_MISMATCH);
        }
        if (declaredSum != amountSum) {
            throw rejected(RejectReason.AMOUNT_SUM_MISMATCH);
        }
    }

    /** 잘못된 바이트를 대체 문자로 바꾸지 않고 거부한다. BOM도 받지 않는다. */
    private static String decode(byte[] content) {
        String text;
        try {
            // newDecoder의 기본 동작은 오류 보고(REPORT)다
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw rejected(RejectReason.INVALID_ENCODING);
        }
        if (text.startsWith("\uFEFF")) {
            throw rejected(RejectReason.INVALID_ENCODING);
        }
        return text;
    }

    /** 꼬리행을 만나기 전에 파일이 끝나면 잘린 파일이다. */
    private static CsvRow required(CsvRow row) {
        if (row == null) {
            throw rejected(RejectReason.TRAILER_MISSING);
        }
        return row;
    }

    private static String oneOf(String value, String first, String second) {
        if (!value.equals(first) && !value.equals(second)) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        return value;
    }

    /** 길이는 DB 컬럼처럼 글자(코드 포인트) 수로 잰다. */
    private static String id(String value) {
        if (value.isEmpty() || value.codePointCount(0, value.length()) > MAX_ID_LENGTH) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        return value;
    }

    /** 있어야 하는 ID는 검증해 돌려주고, 없어야 하는 칸은 비어 있는지 확인해 null로 돌려준다. */
    private static String presentOnlyIf(boolean required, String value) {
        if (required) {
            return id(value);
        }
        if (!value.isEmpty()) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        return null;
    }

    private static long number(String value, Pattern format) {
        if (!format.matcher(value).matches()) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
    }

    /** 두 시각 필드가 함께 쓴다. 값 그대로 저장할 수 없는 시각은 받지 않는다. */
    private static Instant time(String value) {
        if (!UTC_TIME.matcher(value).matches()) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        Instant time;
        try {
            time = Instant.parse(value);
        } catch (DateTimeException e) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        if (time.isBefore(EARLIEST_STORABLE_TIME) || !time.isBefore(STORABLE_TIME_END)) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        return time;
    }

    private static LocalDate date(String value) {
        if (!DATE.matcher(value).matches()) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException e) {
            throw rejected(RejectReason.MALFORMED_ROW);
        }
    }

    private static SourceFileRejectedException rejected(RejectReason reason) {
        return new SourceFileRejectedException(reason);
    }

    private record CsvRow(int lineNo, List<String> fields) {
    }

    /** RFC 4180 읽기. 줄바꿈은 \n만 받고, 인용 밖의 \r과 어긋난 인용은 MALFORMED_ROW다. */
    private static final class CsvReader {

        private final String text;
        private int position;
        private int line = 1;

        CsvReader(String text) {
            this.text = text;
        }

        boolean hasNext() {
            return position < text.length();
        }

        /** 다음 행. 더 없으면 null이다. 마지막 줄바꿈은 없어도 된다. */
        CsvRow next() {
            if (!hasNext()) {
                return null;
            }
            int startLine = line;
            List<String> fields = new ArrayList<>();
            while (true) {
                fields.add(hasNext() && text.charAt(position) == '"' ? quotedField() : plainField());
                if (!hasNext()) {
                    break;
                }
                char separator = text.charAt(position++);
                if (separator == '\n') {
                    line++;
                    break;
                }
                if (separator != ',') {
                    throw rejected(RejectReason.MALFORMED_ROW);
                }
            }
            return new CsvRow(startLine, fields);
        }

        private String plainField() {
            int start = position;
            while (hasNext() && text.charAt(position) != ',' && text.charAt(position) != '\n') {
                char c = text.charAt(position++);
                if (c == '"' || c == '\r') {
                    throw rejected(RejectReason.MALFORMED_ROW);
                }
            }
            return text.substring(start, position);
        }

        private String quotedField() {
            StringBuilder value = new StringBuilder();
            position++;
            while (hasNext()) {
                char c = text.charAt(position++);
                if (c == '"') {
                    if (!hasNext() || text.charAt(position) != '"') {
                        return value.toString();
                    }
                    position++;
                } else if (c == '\n') {
                    line++;
                }
                value.append(c);
            }
            throw rejected(RejectReason.MALFORMED_ROW);
        }
    }
}

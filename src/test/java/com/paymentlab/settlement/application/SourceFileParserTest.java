package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.paymentlab.settlement.application.ParsedSourceFile.AcquisitionRow;
import com.paymentlab.settlement.application.ParsedSourceFile.TransactionRow;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.SourceType;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class SourceFileParserTest {

    private static final LocalDate DAY = LocalDate.parse("2026-12-23");
    private static final String SOURCE = "A";

    private static final String TX_HEADER = "HEADER,TRANSACTIONS,A,2026-12-23,FINAL\n";
    private static final String TX_COLUMNS = "kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt\n";
    private static final String ACQ_HEADER = "HEADER,ACQUISITIONS,A,2026-12-23,FINAL\n";
    private static final String ACQ_COLUMNS =
            "externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,"
                    + "acquisitionDate,payoutGroupId\n";

    /** 영업일 구간 안의 시각 */
    private static final String AT = "2026-12-23T01:00:00Z";
    private static final String AUTH = "AUTH,tx-1,req-1,,1000," + AT + "\n";
    private static final String CANCEL = "CANCEL,tx-2,req-2,tx-1,400," + AT + "\n";
    private static final String PURCHASE = "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23,G-1\n";

    private final SourceFileParser parser = new SourceFileParser(new BusinessCalendar(ZoneId.of("Asia/Seoul")));

    @Test
    void parsesTransactionsAndAcquisitions() {
        ParsedSourceFile transactions = parse(SourceType.TRANSACTIONS,
                TX_HEADER + TX_COLUMNS + AUTH + CANCEL + "TRAILER,2,1400\n");

        assertThat(transactions.type()).isEqualTo(SourceType.TRANSACTIONS);
        assertThat(transactions.source()).isEqualTo(SOURCE);
        assertThat(transactions.businessDate()).isEqualTo(DAY);
        assertThat(transactions.transactions()).containsExactly(
                new TransactionRow(3, "AUTH", "tx-1", "req-1", null, 1000, Instant.parse(AT)),
                new TransactionRow(4, "CANCEL", "tx-2", "req-2", "tx-1", 400, Instant.parse(AT)));
        assertThat(transactions.acquisitions()).isEmpty();

        ParsedSourceFile acquisitions = parse(SourceType.ACQUISITIONS, ACQ_HEADER + ACQ_COLUMNS + PURCHASE
                + "acq-2,ACQ-2,REFUND,tx-1,400,REJECTED,TEST_REJECT,2026-12-25T01:00:00.123456Z,2026-12-23,\n"
                + "TRAILER,2,1400\n");

        assertThat(acquisitions.acquisitions()).containsExactly(
                new AcquisitionRow(3, "acq-1", "ACQ-1", "PURCHASE", "tx-1", 1000, "ACQUIRED", null,
                        Instant.parse(AT), DAY, "G-1"),
                new AcquisitionRow(4, "acq-2", "ACQ-2", "REFUND", "tx-1", 400, "REJECTED", "TEST_REJECT",
                        Instant.parse("2026-12-25T01:00:00.123456Z"), DAY, null));
        assertThat(acquisitions.completeness()).isEqualTo(Completeness.FINAL);
        assertThat(acquisitions.transactions()).isEmpty();
        assertThat(SourceType.TRANSACTIONS.fileType()).isEqualTo("transactions");
        assertThat(SourceType.ACQUISITIONS.fileType()).isEqualTo("acquisitions");
    }

    @Test
    void parsesQuotedFieldsWithCommaQuoteAndNewline() {
        ParsedSourceFile parsed = parse(SourceType.TRANSACTIONS, TX_HEADER + TX_COLUMNS
                + "AUTH,tx-1,\"a,\"\"b\"\"\r\nc\",,1000," + AT + "\n"
                + CANCEL
                + "TRAILER,2,1400\n");

        assertThat(parsed.transactions()).extracting(TransactionRow::merchantRequestId)
                .containsExactly("a,\"b\"\r\nc", "req-2");
        // 인용된 줄바꿈이 있으면 lineNo는 행이 시작하는 줄이고, 다음 행은 그만큼 밀린다
        assertThat(parsed.transactions()).extracting(TransactionRow::lineNo).containsExactly(3, 5);
    }

    @Test
    void emptyFileWithHeaderAndTrailerIsValid() {
        ParsedSourceFile transactions = parse(SourceType.TRANSACTIONS, TX_HEADER + TX_COLUMNS + "TRAILER,0,0\n");
        ParsedSourceFile acquisitions = parse(SourceType.ACQUISITIONS, ACQ_HEADER + ACQ_COLUMNS + "TRAILER,0,0\n");

        assertThat(transactions.transactions()).isEmpty();
        assertThat(acquisitions.acquisitions()).isEmpty();
    }

    @Test
    void rejectsHeaderMismatch() {
        String rest = TX_COLUMNS + "TRAILER,0,0\n";
        for (String header : new String[] {
                "HEADER,ACQUISITIONS,A,2026-12-23,FINAL\n",
                "HEADER,TRANSACTIONS,B,2026-12-23,FINAL\n",
                "HEADER,TRANSACTIONS,A,2026-12-22,FINAL\n",
                "HEADER,TRANSACTIONS,A,2026/12/23,FINAL\n",
                "HEADER,TRANSACTIONS,A\n",
                "HEADER,TRANSACTIONS,A,2026-12-23,FINAL,x\n",
                "HEAD,TRANSACTIONS,A,2026-12-23,FINAL\n"}) {
            assertRejected(SourceType.TRANSACTIONS, header + rest, RejectReason.HEADER_MISMATCH);
        }
        assertRejected(SourceType.TRANSACTIONS, TX_HEADER + ACQ_COLUMNS + "TRAILER,0,0\n",
                RejectReason.COLUMN_MISMATCH);
        assertRejected(SourceType.TRANSACTIONS,
                TX_HEADER + "extTxId,kind,merchantRequestId,originalExtTxId,amount,occurredAt\nTRAILER,0,0\n",
                RejectReason.COLUMN_MISMATCH);
    }

    @Test
    void fourFieldHeaderIsHeaderMismatch() {
        assertRejected(SourceType.TRANSACTIONS,
                "HEADER,TRANSACTIONS,A,2026-12-23\n" + TX_COLUMNS + "TRAILER,0,0\n", RejectReason.HEADER_MISMATCH);
        assertRejected(SourceType.ACQUISITIONS,
                "HEADER,ACQUISITIONS,A,2026-12-23\n" + ACQ_COLUMNS + "TRAILER,0,0\n", RejectReason.HEADER_MISMATCH);
    }

    @Test
    void unknownCompletenessIsHeaderMismatch() {
        for (String completeness : new String[] {"", "final", "Partial", "DONE", "FINAL "}) {
            assertRejected(SourceType.ACQUISITIONS,
                    "HEADER,ACQUISITIONS,A,2026-12-23," + completeness + "\n" + ACQ_COLUMNS + "TRAILER,0,0\n",
                    RejectReason.HEADER_MISMATCH);
        }
    }

    @Test
    void partialTransactionsFileIsRejected() {
        assertRejected(SourceType.TRANSACTIONS,
                "HEADER,TRANSACTIONS,A,2026-12-23,PARTIAL\n" + TX_COLUMNS + "TRAILER,0,0\n",
                RejectReason.HEADER_MISMATCH);
        assertThat(parse(SourceType.ACQUISITIONS,
                "HEADER,ACQUISITIONS,A,2026-12-23,PARTIAL\n" + ACQ_COLUMNS + "TRAILER,0,0\n").completeness())
                .isEqualTo(Completeness.PARTIAL);
    }

    @Test
    void acquisitionRowsCarryOriginalAndGroup() {
        ParsedSourceFile parsed = parse(SourceType.ACQUISITIONS, ACQ_HEADER + ACQ_COLUMNS
                + "acq-1,ACQ-1,PURCHASE," + "o".repeat(64) + ",1000,ACQUIRED,," + AT + ",2026-12-23,"
                + "g".repeat(64) + "\n"
                + "acq-2,ACQ-2,PURCHASE,tx-2,1000,REJECTED,TEST_REJECT," + AT + ",2026-12-23,\n"
                + "TRAILER,2,2000\n");

        assertThat(parsed.acquisitions())
                .extracting(AcquisitionRow::originalExtTxId, AcquisitionRow::payoutGroupId)
                .containsExactly(tuple("o".repeat(64), "g".repeat(64)), tuple("tx-2", null));
    }

    @Test
    void rejectsMissingOriginalOrMisplacedGroupId() {
        for (String row : new String[] {
                "acq-1,ACQ-1,PURCHASE,,1000,ACQUIRED,," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23,",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,REJECTED,TEST_REJECT," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE," + "o".repeat(65) + ",1000,ACQUIRED,," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23," + "g".repeat(65)}) {
            assertRejected(SourceType.ACQUISITIONS, acquisitions(row), RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsTruncatedOrTrailerMismatch() {
        for (String content : new String[] {"", TX_HEADER, TX_HEADER + TX_COLUMNS, TX_HEADER + TX_COLUMNS + AUTH}) {
            assertRejected(SourceType.TRANSACTIONS, content, RejectReason.TRAILER_MISSING);
        }
        String body = TX_HEADER + TX_COLUMNS + AUTH;
        // 행 중간에서 잘리면 꼬리행보다 먼저 만나는 잘못된 행이다
        assertRejected(SourceType.TRANSACTIONS, body + "AUTH,tx-2,re", RejectReason.MALFORMED_ROW);
        assertRejected(SourceType.TRANSACTIONS, body + "TRAILER,2,1000\n", RejectReason.ROW_COUNT_MISMATCH);
        assertRejected(SourceType.TRANSACTIONS, body + "TRAILER,1,999\n", RejectReason.AMOUNT_SUM_MISMATCH);
        for (String trailer : new String[] {"TRAILER,1\n", "TRAILER,1,1000,x\n", "TRAILER,01,1000\n",
                "TRAILER,1,-1000\n", "TRAILER,1,9223372036854775808\n"}) {
            assertRejected(SourceType.TRANSACTIONS, body + trailer, RejectReason.MALFORMED_ROW);
        }
        for (String after : new String[] {"\n", AUTH, "TRAILER,1,1000\n", " "}) {
            assertRejected(SourceType.TRANSACTIONS, body + "TRAILER,1,1000\n" + after, RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsRowOutsideBusinessDate() {
        assertRejected(SourceType.ACQUISITIONS,
                acquisitions("acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-24,G-1"),
                RejectReason.ROW_OUT_OF_BUSINESS_DATE);
        // 구간은 [12-22T15:00Z, 12-23T15:00Z)다
        for (String at : new String[] {"2026-12-22T14:59:59.999999Z", "2026-12-23T15:00:00Z"}) {
            assertRejected(SourceType.TRANSACTIONS, transactions("AUTH,tx-1,req-1,,1000," + at),
                    RejectReason.ROW_OUT_OF_BUSINESS_DATE);
        }
        for (String at : new String[] {"2026-12-22T15:00:00Z", "2026-12-23T14:59:59.999999Z"}) {
            assertThat(parse(SourceType.TRANSACTIONS, transactions("AUTH,tx-1,req-1,,1000," + at)).transactions())
                    .hasSize(1);
        }
    }

    @Test
    void rejectsNonPositiveOrNonIntegerAmounts() {
        for (String amount : new String[] {"0", "-1", "1.0", "1e3", "+1", "01", "", " 1000", "9223372036854775808"}) {
            assertRejected(SourceType.TRANSACTIONS,
                    TX_HEADER + TX_COLUMNS + "AUTH,tx-1,req-1,," + amount + "," + AT + "\nTRAILER,1,1000\n",
                    RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsAmountSumOverflow() {
        String max = Long.toString(Long.MAX_VALUE);
        assertRejected(SourceType.TRANSACTIONS, TX_HEADER + TX_COLUMNS
                + "AUTH,tx-1,req-1,," + max + "," + AT + "\n"
                + "AUTH,tx-2,req-2,," + max + "," + AT + "\n"
                + "AUTH,tx-3,req-3,,3," + AT + "\n"
                // 넘침을 막지 않으면 합이 돌아 1이 되어 꼬리행과 맞아 버린다
                + "TRAILER,3,1\n", RejectReason.AMOUNT_SUM_MISMATCH);
    }

    @Test
    void rejectsBomAndCrlf() {
        String valid = TX_HEADER + TX_COLUMNS + AUTH + "TRAILER,1,1000\n";

        assertRejected(SourceType.TRANSACTIONS, "\uFEFF" + valid, RejectReason.INVALID_ENCODING);
        assertRejected(SourceType.TRANSACTIONS, valid.replace("\n", "\r\n"), RejectReason.MALFORMED_ROW);
        assertRejected(SourceType.TRANSACTIONS, transactions("AUTH,tx\r1,req-1,,1000," + AT),
                RejectReason.MALFORMED_ROW);
        // 닫히지 않은 인용, 닫는 인용 뒤의 문자, 인용하지 않은 필드 안의 큰따옴표
        for (String id : new String[] {"\"tx-1", "\"tx\"-1", "tx\"1"}) {
            assertRejected(SourceType.TRANSACTIONS, transactions("AUTH," + id + ",req-1,,1000," + AT),
                    RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void acceptsMissingFinalNewline() {
        ParsedSourceFile parsed = parse(SourceType.TRANSACTIONS, TX_HEADER + TX_COLUMNS + AUTH + "TRAILER,1,1000");

        assertThat(parsed.transactions()).hasSize(1);
    }

    @Test
    void rejectsInvalidUtf8AndOverlongIds() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes((TX_HEADER + TX_COLUMNS + "AUTH,tx-").getBytes(StandardCharsets.UTF_8));
        bytes.write(0xC3);
        bytes.writeBytes((",req-1,,1000," + AT + "\nTRAILER,1,1000\n").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> parser.parse(SourceType.TRANSACTIONS, SOURCE, DAY, bytes.toByteArray()))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.INVALID_ENCODING));

        // 길이는 글자(코드 포인트) 수다. 보조 평면 문자 64자도 받는다
        for (String id : new String[] {"x".repeat(64), "\uD83D\uDE00".repeat(64), "\"" + "\"\"".repeat(64) + "\""}) {
            assertThat(parse(SourceType.TRANSACTIONS, transactions("AUTH," + id + ",req-1,,1000," + AT))
                    .transactions()).hasSize(1);
        }
        String tooLong = "x".repeat(65);
        for (String row : new String[] {
                "AUTH," + tooLong + ",req-1,,1000," + AT,
                "AUTH,tx-1," + tooLong + ",,1000," + AT,
                "CANCEL,tx-2,req-2," + tooLong + ",1000," + AT,
                "AUTH,,req-1,,1000," + AT,
                "AUTH,tx-1,,,1000," + AT}) {
            assertRejected(SourceType.TRANSACTIONS, transactions(row), RejectReason.MALFORMED_ROW);
        }
        for (String row : new String[] {
                tooLong + ",ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23,G-1",
                "acq-1," + tooLong + ",PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,REJECTED," + tooLong + "," + AT + ",2026-12-23,"}) {
            assertRejected(SourceType.ACQUISITIONS, acquisitions(row), RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsFieldCombinations() {
        for (String row : new String[] {
                "AUTH,tx-1,req-1,tx-0,1000," + AT,
                "CANCEL,tx-2,req-2,,1000," + AT,
                "PURCHASE,tx-1,req-1,,1000," + AT,
                "auth,tx-1,req-1,,1000," + AT,
                "AUTH,tx-1,req-1,,1000,2026-12-23T10:00:00+09:00",
                "AUTH,tx-1,req-1,,1000,2026-12-23T25:00:00Z",
                "AUTH,tx-1,req-1,,1000",
                "AUTH,tx-1,req-1,,1000," + AT + ",x"}) {
            assertRejected(SourceType.TRANSACTIONS, transactions(row), RejectReason.MALFORMED_ROW);
        }
        for (String row : new String[] {
                "acq-1,ACQ-1,AUTH,tx-1,1000,ACQUIRED,," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACCEPTED,," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,TEST_REJECT," + AT + ",2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,REJECTED,," + AT + ",2026-12-23,",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,,2026-12-23,2026-12-23,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",2026-13-01,G-1",
                "acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + AT + ",+12026-12-23,G-1"}) {
            assertRejected(SourceType.ACQUISITIONS, acquisitions(row), RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsOutOfRangeTimeOfDay() {
        for (String time : new String[] {"2026-12-23T24:00:00Z", "9999-12-31T24:00:00Z", "2026-12-22T23:60:00Z",
                "2026-12-22T23:59:60Z"}) {
            assertRejected(SourceType.TRANSACTIONS, transactions("AUTH,tx-1,req-1,,1000," + time),
                    RejectReason.MALFORMED_ROW);
            assertRejected(SourceType.ACQUISITIONS,
                    acquisitions("acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + time + ",2026-12-23,G-1"),
                    RejectReason.MALFORMED_ROW);
        }
    }

    @Test
    void rejectsTimesThatCannotBeStoredAsTheyAre() {
        // 그 시각이 속한 영업일의 거래 내역이라도 1582-10-15T00:00:00Z보다 이르면 거부한다
        LocalDate old = LocalDate.parse("1582-10-14");
        assertThatThrownBy(() -> parse(SourceType.TRANSACTIONS, old,
                "HEADER,TRANSACTIONS,A,1582-10-14,FINAL\n" + TX_COLUMNS
                        + "AUTH,tx-1,req-1,,1000,1582-10-14T03:00:00Z\nTRAILER,1,1000\n"))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.MALFORMED_ROW));
        assertThat(parse(SourceType.TRANSACTIONS, LocalDate.parse("1582-10-15"),
                "HEADER,TRANSACTIONS,A,1582-10-15,FINAL\n" + TX_COLUMNS
                        + "AUTH,tx-1,req-1,,1000,1582-10-15T00:00:00Z\nTRAILER,1,1000\n").transactions()).hasSize(1);

        for (String time : new String[] {"1582-10-15T00:00:00Z", "9999-12-31T23:59:59.999999Z"}) {
            assertThat(parse(SourceType.ACQUISITIONS,
                    acquisitions("acq-1,ACQ-1,PURCHASE,tx-1,1000,ACQUIRED,," + time + ",2026-12-23,G-1")).acquisitions())
                    .hasSize(1);
        }
    }

    /** 1000원 한 행짜리 거래 내역 */
    private static String transactions(String row) {
        return TX_HEADER + TX_COLUMNS + row + "\nTRAILER,1,1000\n";
    }

    private static String acquisitions(String row) {
        return ACQ_HEADER + ACQ_COLUMNS + row + "\nTRAILER,1,1000\n";
    }

    private ParsedSourceFile parse(SourceType type, String content) {
        return parse(type, DAY, content);
    }

    private ParsedSourceFile parse(SourceType type, LocalDate businessDate, String content) {
        return parser.parse(type, SOURCE, businessDate, content.getBytes(StandardCharsets.UTF_8));
    }

    private void assertRejected(SourceType type, String content, RejectReason reason) {
        assertThatThrownBy(() -> parse(type, content))
                .as(content)
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).as(content).isEqualTo(reason));
    }
}

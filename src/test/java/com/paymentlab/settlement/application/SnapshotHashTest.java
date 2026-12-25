package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.SnapshotHash.Adjustment;
import com.paymentlab.settlement.application.SnapshotHash.Group;
import com.paymentlab.settlement.application.SnapshotHash.Line;
import com.paymentlab.settlement.application.SnapshotHash.Run;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 해시 텍스트(4c 설계 5.7)의 형식과 정렬. */
class SnapshotHashTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final String HEADER = "PAYMENTLAB-SETTLEMENT-SNAPSHOT/1\n";
    private static final Run RUN = new Run(DAY, 1, "1");

    private static Group group(String provider, String groupId, String feeRate, Line... lines) {
        return new Group(provider, groupId, LocalDate.of(2026, 12, 18), "SCHEDULED", 210_000, 0, 210_000,
                new BigDecimal(feeRate), 3_150, 206_850, 3_150, 210_000, 206_850, 0, List.of(lines));
    }

    private static Line line(String externalId, String requestId, long amount) {
        return new Line(externalId, requestId, "PURCHASE", amount, amount, true, null);
    }

    private static Adjustment adjustment(String ref, long amount) {
        return new Adjustment(ref, "A", "A-PG-1", null, amount, "입금 차이 조정");
    }

    /** 텍스트에서 해당 종류의 줄만 뽑아 지정한 칸의 값을 순서대로 돌려준다. */
    private static List<String> column(String text, String tag, int index) {
        return Arrays.stream(text.split("\n"))
                .filter(row -> row.startsWith(tag + "|"))
                .map(row -> row.split("\\|", -1)[index])
                .toList();
    }

    @Test
    void goldenTextAndDigest() {
        List<Group> groups = List.of(group("A", "A-PG-1", "0.015", line("A-ACQ-1", "ACQ-11", 100_000),
                line("A-ACQ-2", "ACQ-12", 110_000)));
        List<Adjustment> adjustments = List.of(adjustment("ADJ-1", -100));

        assertThat(SnapshotHash.text(RUN, groups, adjustments)).isEqualTo("""
                PAYMENTLAB-SETTLEMENT-SNAPSHOT/1
                RUN|2026-12-16|1|1
                G|A|A-PG-1|2026-12-18|SCHEDULED|210000|0|210000|0.015000|3150|206850|3150|210000|206850|0
                L|A-ACQ-1|ACQ-11|PURCHASE|100000|100000|1|
                L|A-ACQ-2|ACQ-12|PURCHASE|110000|110000|1|
                A|ADJ-1|A|A-PG-1||-100|입금 차이 조정
                """);
        assertThat(SnapshotHash.of(RUN, groups, adjustments))
                .isEqualTo("bc35e49bd7d606b2bf7db0dd0b0bac5252e3a16e2088b51960fbab170130ea42");
    }

    @Test
    void emptyRunWithoutPolicyVersion() {
        Run run = new Run(DAY, 2, null);

        assertThat(SnapshotHash.text(run, List.of(), List.of())).isEqualTo(HEADER + "RUN|2026-12-16|2|\n");
        assertThat(SnapshotHash.of(run, List.of(), List.of()))
                .isEqualTo("772505bff3cf1c78cb583359a4b3dd46a25c2012b680818ee3669cf5d36c12ef");
    }

    @Test
    void orderDoesNotDependOnInputOrder() {
        Line first = line("X-1", "R-1", 1);
        Line second = line("X-2", "R-2", 2);
        Group a = group("A", "G-1", "0.015", first, second);
        Group b = group("B", "G-1", "0.015", line("Y-1", "R-3", 3));
        Adjustment x = adjustment("ADJ-1", 1);
        Adjustment y = adjustment("ADJ-2", 2);

        String ordered = SnapshotHash.text(RUN, List.of(a, b), List.of(x, y));
        String shuffled = SnapshotHash.text(RUN,
                List.of(b, group("A", "G-1", "0.015", second, first)), List.of(y, x));

        assertThat(shuffled).isEqualTo(ordered);
        assertThat(column(ordered, "L", 1)).containsExactly("X-1", "X-2", "Y-1");
        assertThat(column(ordered, "A", 1)).containsExactly("ADJ-1", "ADJ-2");
        // 조정 줄은 모든 그룹 뒤에 온다
        assertThat(ordered.indexOf("\nA|")).isGreaterThan(ordered.lastIndexOf("\nL|"));
    }

    @Test
    void sortsByUnsignedUtf8BytesNotByLocaleOrUtf16() {
        // U+FF5E는 UTF-16 단위로 비교하면 U+1F600(대리 쌍)보다 뒤지만 UTF-8 바이트로는 앞이다
        List<String> expected = List.of("B", "Z", "a", "가", "\uFF5E", "\uD83D\uDE00");
        List<String> input = List.of("\uD83D\uDE00", "a", "가", "Z", "\uFF5E", "B");

        String text = SnapshotHash.text(RUN,
                List.of(group("A", "G-1", "0.015", input.stream().map(id -> line(id, "R", 1)).toArray(Line[]::new))),
                input.stream().map(ref -> adjustment(ref, 1)).toList());

        assertThat(column(text, "L", 1)).containsExactlyElementsOf(expected);
        assertThat(column(text, "A", 1)).containsExactlyElementsOf(expected);
    }

    @Test
    void groupOrderUsesProviderThenGroupId() {
        String text = SnapshotHash.text(RUN, List.of(group("B", "G-1", "0.015"), group("A", "G-2", "0.015"),
                group("a", "G-0", "0.015"), group("A", "G-10", "0.015")), List.of());

        assertThat(column(text, "G", 1)).containsExactly("A", "A", "B", "a");
        assertThat(column(text, "G", 2)).containsExactly("G-10", "G-2", "G-1", "G-0");
    }

    @Test
    void escapesBackslashPipeLfAndCr() {
        Adjustment odd = new Adjustment("a|b\\c\nd\re", "A", "g|1", "x\\y", 1, "첫 줄\n둘째 줄");

        String text = SnapshotHash.text(RUN, List.of(), List.of(odd));

        assertThat(text).isEqualTo(HEADER + "RUN|2026-12-16|1|1\n"
                + "A|a\\|b\\\\c\\nd\\re|A|g\\|1|x\\\\y|1|첫 줄\\n둘째 줄\n");
    }

    @Test
    void nullValuesAreEmptyAndUncountedIsZero() {
        Line uncounted = new Line("A-ACQ-9", "DIRECT-1", "REFUND", 500, null, false, "NO_REQUEST");

        String text = SnapshotHash.text(RUN, List.of(group("A", "G-1", "0.015", uncounted)), List.of());

        assertThat(text).contains("\nL|A-ACQ-9|DIRECT-1|REFUND|500||0|NO_REQUEST\n");
    }

    @Test
    void feeRateAlwaysHasSixDecimals() {
        String text = SnapshotHash.text(RUN, List.of(group("A", "G-1", "0.02"), group("B", "G-2", "0")), List.of());

        assertThat(column(text, "G", 8)).containsExactly("0.020000", "0.000000");
    }

    @Test
    void longMinValueAmount() {
        String text = SnapshotHash.text(RUN, List.of(), List.of(adjustment("ADJ-MIN", Long.MIN_VALUE)));

        assertThat(text).contains("\nA|ADJ-MIN|A|A-PG-1||-9223372036854775808|입금 차이 조정\n");
    }
}

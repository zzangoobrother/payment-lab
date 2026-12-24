package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class CsvTamperTest {

    private static final String FILE = """
            HEADER,TRANSACTIONS,A,2026-12-15,FINAL
            kind,extTxId,amount
            AUTH,TX-1,100
            AUTH,"TX,""2""\",200
            TRAILER,2,300
            """;

    private static CsvTamper tamper() {
        return CsvTamper.of(FILE.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(CsvTamper tamper) {
        return new String(tamper.build(), StandardCharsets.UTF_8);
    }

    @Test
    void untouchedFileIsRebuiltByteForByte() {
        assertThat(text(tamper())).isEqualTo(FILE);
    }

    @Test
    void trailerIsRecalculatedAfterEdits() {
        String result = text(tamper()
                .removeRow(row -> row.get(1).equals("TX-1"))
                .replace(row -> row.get(1).equals("TX,\"2\""), row -> List.of(row.get(0), row.get(1), "250"))
                .addRow(List.of("CANCEL", "TX-3", "50")));

        assertThat(result).isEqualTo("""
                HEADER,TRANSACTIONS,A,2026-12-15,FINAL
                kind,extTxId,amount
                AUTH,"TX,""2""\",250
                CANCEL,TX-3,50
                TRAILER,2,300
                """);
    }

    @Test
    void headerCanBeChanged() {
        String result = text(tamper().header(header -> List.of(header.get(0), header.get(1), "B", header.get(3), header.get(4))));

        assertThat(result).startsWith("HEADER,TRANSACTIONS,B,2026-12-15,FINAL\n");
    }

    @Test
    void predicateMatchingNothingFails() {
        assertThatThrownBy(() -> tamper().removeRow(row -> false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tamper().replace(row -> false, row -> row))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void recomputesNegativeNetAmountSumForPayouts() {
        byte[] file = """
                HEADER,PAYOUTS,A,2026-12-15,FINAL
                payoutGroupId,merchantId,netAmount,feeAmount
                G-1,M001,1000,15
                TRAILER,1,1000
                """.getBytes(StandardCharsets.UTF_8);

        String result = text(CsvTamper.of(file).addRow(List.of("G-2", "M001", "-31000", "0")));

        assertThat(result).endsWith("TRAILER,2,-30000\n");
    }
}

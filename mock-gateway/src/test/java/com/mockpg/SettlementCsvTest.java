package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SettlementCsvTest {

    @Test
    void plainValuesAreNotQuoted() {
        assertThat(SettlementCsv.field("A-1 b")).isEqualTo("A-1 b");
        assertThat(SettlementCsv.field("")).isEmpty();
        // 값이 없는 칸(원거래 ID, 거절 코드)은 빈 칸이다
        assertThat(SettlementCsv.field(null)).isEmpty();
    }

    @Test
    void commaQuoteAndNewlinesAreQuoted() {
        assertThat(SettlementCsv.field("a,b")).isEqualTo("\"a,b\"");
        assertThat(SettlementCsv.field("a\"b")).isEqualTo("\"a\"\"b\"");
        assertThat(SettlementCsv.field("a\rb")).isEqualTo("\"a\rb\"");
        assertThat(SettlementCsv.field("a\nb")).isEqualTo("\"a\nb\"");
    }
}

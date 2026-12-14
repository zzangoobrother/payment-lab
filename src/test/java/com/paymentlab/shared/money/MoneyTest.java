package com.paymentlab.shared.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class MoneyTest {

    @Test
    void rejectsNegativeValue() {
        assertThatThrownBy(() -> Money.won(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void plusAndSum() {
        assertThat(Money.won(20000).plus(Money.won(80000))).isEqualTo(Money.won(100000));
        assertThat(Money.sum(List.of(Money.won(20000), Money.won(80000)))).isEqualTo(Money.won(100000));
        assertThat(Money.sum(List.of())).isEqualTo(Money.ZERO);
    }

    @Test
    void minusBelowZeroIsRejected() {
        assertThatThrownBy(() -> Money.won(100).minus(Money.won(101)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void plusOverflowIsRejected() {
        assertThatThrownBy(() -> Money.won(Long.MAX_VALUE).plus(Money.won(1)))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void equalityIsByValue() {
        assertThat(Money.won(80000)).isEqualTo(Money.won(80000));
        assertThat(Money.won(80000).compareTo(Money.won(80000))).isZero();
    }

    @Test
    void serializesAsPlainNumber() {
        JsonMapper mapper = JsonMapper.builder().build();
        assertThat(mapper.writeValueAsString(Money.won(80000))).isEqualTo("80000");
        assertThat(mapper.readValue("80000", Money.class)).isEqualTo(Money.won(80000));
    }

    @Test
    void converterMapsToLongAndBack() {
        MoneyConverter converter = new MoneyConverter();
        assertThat(converter.convertToDatabaseColumn(Money.won(5))).isEqualTo(5L);
        assertThat(converter.convertToEntityAttribute(5L)).isEqualTo(Money.won(5));
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToEntityAttribute(null)).isNull();
    }
}

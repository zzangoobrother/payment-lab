package com.paymentlab.shared.money;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** Money를 BIGINT 컬럼(원 단위)으로 변환한다. null은 null로 유지한다. */
@Converter(autoApply = true)
public class MoneyConverter implements AttributeConverter<Money, Long> {

    @Override
    public Long convertToDatabaseColumn(Money attribute) {
        return attribute == null ? null : attribute.value();
    }

    @Override
    public Money convertToEntityAttribute(Long dbData) {
        return dbData == null ? null : Money.won(dbData);
    }
}

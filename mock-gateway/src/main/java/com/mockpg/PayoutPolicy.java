package com.mockpg;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 지급 수수료와 지급 예정일 규칙. 설정이 잘못되면 기동에 실패한다. */
@Component
public class PayoutPolicy {

    private final int delayDays;
    private final BigDecimal feeRate;

    public PayoutPolicy(@Value("${mockpg.payout-delay-days:2}") int delayDays,
            @Value("${mockpg.fee-rate:0.015}") BigDecimal feeRate) {
        if (delayDays < 0) {
            throw new IllegalArgumentException("mockpg.payout-delay-days는 0 이상이어야 합니다: " + delayDays);
        }
        if (feeRate.signum() < 0 || feeRate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("mockpg.fee-rate는 0 이상 1 미만이어야 합니다: " + feeRate);
        }
        this.delayDays = delayDays;
        this.feeRate = feeRate;
    }

    /** 그룹의 순매입액에 대한 수수료. 원 미만은 버리고, 순매입액이 0 이하면 0이다. */
    public long feeOf(long grossAmount) {
        if (grossAmount <= 0) {
            return 0;
        }
        return BigDecimal.valueOf(grossAmount).multiply(feeRate).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    /** 지급 예정일 = 매입 영업일 + 지급 지연 일수(달력일). */
    public LocalDate expectedDate(LocalDate acquisitionDate) {
        return acquisitionDate.plusDays(delayDays);
    }
}

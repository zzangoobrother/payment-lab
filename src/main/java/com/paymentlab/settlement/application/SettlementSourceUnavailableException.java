package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SourceType;
import java.time.LocalDate;

/** 결제사에서 원천 파일을 받지 못했다. */
public class SettlementSourceUnavailableException extends RuntimeException {

    public SettlementSourceUnavailableException(String provider, SourceType type, LocalDate businessDate,
            String reason) {
        super("원천 파일을 받지 못했습니다: provider=" + provider + ", type=" + type + ", businessDate="
                + businessDate + ", reason=" + reason);
    }
}

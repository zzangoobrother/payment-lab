package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SourceType;
import java.time.LocalDate;

/** 결제사에서 원천 파일을 받지 못했다. */
public class SettlementSourceUnavailableException extends RuntimeException {

    private final LocalDate businessDate;
    private final String reason;

    public SettlementSourceUnavailableException(String provider, SourceType type, LocalDate businessDate,
            String reason) {
        super("원천 파일을 받지 못했습니다: provider=" + provider + ", type=" + type + ", businessDate="
                + businessDate + ", reason=" + reason);
        this.businessDate = businessDate;
        this.reason = reason;
    }

    /** 받지 못한 파일의 영업일. */
    public LocalDate businessDate() {
        return businessDate;
    }

    /** 게이트웨이가 준 사유 이름. */
    public String reason() {
        return reason;
    }
}

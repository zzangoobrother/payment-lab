package com.paymentlab.settlement.domain;

import java.util.Locale;

/** 원천 파일 종류(설계 5.5). 이름은 파일 머리행의 {type}과 같다. */
public enum SourceType {
    TRANSACTIONS,
    ACQUISITIONS,
    PAYOUTS,
    /** 은행 입금. 결제사가 내보내지 않아 업로드로만 들어온다. */
    DEPOSITS;

    /** 결제사 파일 내보내기 경로의 {type}이다. */
    public String fileType() {
        return name().toLowerCase(Locale.ROOT);
    }
}

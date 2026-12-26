package com.paymentlab.settlement.domain;

import java.util.Locale;

/** 원천 파일 종류(설계 5.5). 이름은 파일 머리행의 {type}과 같다. */
public enum SourceType {
    TRANSACTIONS,
    ACQUISITIONS,
    PAYOUTS,
    /** 은행 입금. 결제사가 내보내지 않아 업로드로만 들어온다. */
    DEPOSITS;

    /**
     * 이 원천의 이슈(적재의 상충, 파일 미도착)가 속한 대사 단계. 이슈를 만드는 곳과 마감이 모으는 곳이 어긋나면
     * 열린 이슈가 마감을 막지 않는다.
     */
    public IssueStage stage() {
        return switch (this) {
            case TRANSACTIONS -> IssueStage.AUTHORIZATION;
            case ACQUISITIONS -> IssueStage.ACQUISITION;
            case PAYOUTS, DEPOSITS -> IssueStage.DEPOSIT;
        };
    }

    /** 결제사 파일 내보내기 경로의 {type}이다. */
    public String fileType() {
        return name().toLowerCase(Locale.ROOT);
    }
}

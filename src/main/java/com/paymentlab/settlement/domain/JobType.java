package com.paymentlab.settlement.domain;

/** 정산 작업 종류(설계 5.8). */
public enum JobType {
    SUBMIT_ACQUISITION,
    IMPORT_TRANSACTIONS,
    IMPORT_ACQUISITIONS,
    IMPORT_PAYOUTS,
    /** 업로드로만 생기는 실행 기록이다. scope는 은행 계좌 참조다. */
    IMPORT_DEPOSITS,
    RECONCILE,
    /** 영업일 마감(4c 설계 5.3). scope는 "*"이며 대사처럼 모든 작업과 배타다. */
    CLOSE_SETTLEMENT
}

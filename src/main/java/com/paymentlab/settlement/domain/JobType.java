package com.paymentlab.settlement.domain;

/** 정산 작업 종류(설계 5.8). */
public enum JobType {
    SUBMIT_ACQUISITION,
    IMPORT_TRANSACTIONS,
    IMPORT_ACQUISITIONS,
    RECONCILE
}

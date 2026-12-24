package com.paymentlab.settlement.domain;

/** 대사 이슈 유형(설계 5.7). 유형마다 처리 구분이 하나다. */
public enum IssueType {
    INTERNAL_MISSING(IssueHandling.AUTO),
    EXTERNAL_MISSING(IssueHandling.AUTO),
    NOT_ACQUIRED(IssueHandling.AUTO),
    SOURCE_FILE_MISSING(IssueHandling.AUTO),
    DUPLICATE_EXTERNAL(IssueHandling.MANUAL),
    AMOUNT_MISMATCH(IssueHandling.MANUAL),
    EXTERNAL_ID_MISMATCH(IssueHandling.MANUAL),
    ACQUISITION_REJECTED(IssueHandling.MANUAL),
    UNEXPECTED_ACQUISITION(IssueHandling.MANUAL),
    ACQUISITION_KIND_MISMATCH(IssueHandling.MANUAL),
    ACQUISITION_ORIGINAL_MISMATCH(IssueHandling.MANUAL),
    ACQUISITION_AMOUNT_MISMATCH(IssueHandling.MANUAL),
    ACQUISITION_LATE(IssueHandling.MANUAL),
    DUPLICATE_ACQUISITION(IssueHandling.MANUAL),
    ORPHAN_POINT_RESERVATION(IssueHandling.MANUAL),
    SOURCE_CONFLICT(IssueHandling.MANUAL);

    private final IssueHandling handling;

    IssueType(IssueHandling handling) {
        this.handling = handling;
    }

    public IssueHandling handling() {
        return handling;
    }
}

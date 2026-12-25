package com.paymentlab.settlement.domain;

/** 일별 체인의 결제사 단계(4d 설계 5.3). 선언 순서가 실행 순서다. */
public enum ChainStep {
    SUBMIT(JobType.SUBMIT_ACQUISITION),
    TRANSACTIONS(JobType.IMPORT_TRANSACTIONS),
    PAYOUTS(JobType.IMPORT_PAYOUTS),
    ACQUISITIONS(JobType.IMPORT_ACQUISITIONS);

    private final JobType jobType;

    ChainStep(JobType jobType) {
        this.jobType = jobType;
    }

    public JobType jobType() {
        return jobType;
    }
}

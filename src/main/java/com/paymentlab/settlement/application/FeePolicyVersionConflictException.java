package com.paymentlab.settlement.application;

/** 같은 정책 버전이 다른 적용 시작일이나 요율로 이미 등록돼 있다. */
public class FeePolicyVersionConflictException extends RuntimeException {

    public FeePolicyVersionConflictException(String version) {
        super("같은 버전이 다른 내용으로 이미 등록되었습니다: " + version);
    }
}

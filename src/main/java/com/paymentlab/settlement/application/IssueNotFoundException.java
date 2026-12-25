package com.paymentlab.settlement.application;

/** 없는 이슈다. */
public class IssueNotFoundException extends RuntimeException {

    public IssueNotFoundException(long issueId) {
        super("이슈가 없습니다: " + issueId);
    }
}

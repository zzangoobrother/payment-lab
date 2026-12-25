package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStatus;

/** OPEN이 아닌 이슈는 수동 종결할 수 없다. */
public class IssueNotOpenException extends RuntimeException {

    public IssueNotOpenException(long issueId, IssueStatus status) {
        super("OPEN 이슈가 아닙니다: " + issueId + " " + status);
    }
}

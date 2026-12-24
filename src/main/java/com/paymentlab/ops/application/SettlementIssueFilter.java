package com.paymentlab.ops.application;

import com.paymentlab.settlement.domain.IssueHandling;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import java.time.LocalDate;

/**
 * 대사 이슈 목록 조건. null인 조건은 적용하지 않는다.
 *
 * @param handling 유형의 처리 구분
 * @param from     business_date 하한(이상)
 * @param to       business_date 상한(이하)
 */
public record SettlementIssueFilter(IssueStage stage, IssueType issueType, IssueStatus status,
        IssueHandling handling, String provider, LocalDate from, LocalDate to) {
}

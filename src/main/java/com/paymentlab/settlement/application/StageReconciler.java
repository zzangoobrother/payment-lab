package com.paymentlab.settlement.application;

/**
 * 대사의 한 단계. 빈의 @Order 순으로 돈다(승인 1, 매입 2, 입금 3, 원천 도착 4, 내부 점검 5).
 * 이슈는 IssueRecorder로만 쓴다.
 */
public interface StageReconciler {

    void reconcile(ReconcileTargets targets, ReconcileScope scope);
}

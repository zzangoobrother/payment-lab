package com.paymentlab.settlement.application;

import java.util.List;
import java.util.Set;

/**
 * 대사 한 번이 평가할 단위(설계 5.7 평가 대상). 파일 미도착과 내부 점검 단위는 각 재조정기가 스스로 모은다.
 *
 * @param entryIds                   매입 단위인 카드 원장 ID
 * @param orphanAcquisitionRecordIds ACQREC 단위의 매입 결과 ID
 * @param payoutGroups               평가할 지급 그룹
 * @param depositIds                 DEPOSIT 단위의 입금 ID
 * @param importFileIds              이번 대사가 성공하면 반영됐다고 표시할 파일
 */
public record ReconcileTargets(Set<AuthKey> authKeys, Set<Long> entryIds, Set<Long> orphanAcquisitionRecordIds,
        Set<PayoutGroupKey> payoutGroups, Set<Long> depositIds, List<Long> importFileIds) {
}

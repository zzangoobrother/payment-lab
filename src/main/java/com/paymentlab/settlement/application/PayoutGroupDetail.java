package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.PayoutRecord;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 지급 그룹 하나의 근거(설계 5.9). 대사와 조회가 같은 값을 읽는다.
 *
 * @param facts 판정 입력
 * @param payout 지급 예정. 없으면 null
 * @param acquisitionDates 지급 예정과 그 그룹을 가리키는 ACQUIRED 결과의 매입 영업일
 * @param members 구성 거래. 그 그룹을 가리키는 ACQUIRED 결과마다 하나이며 적재 순이다
 * @param deposits payout_ref가 이 그룹을 가리키는 입금
 */
public record PayoutGroupDetail(PayoutGroupFacts facts, PayoutRecord payout, Set<LocalDate> acquisitionDates,
        List<Member> members, List<DepositRecord> deposits) {

    /**
     * 구성 거래 하나.
     *
     * @param entryId 대응 청구가 없으면 entryId, paymentId, requestAmount는 null
     * @param counted 우리 순매입액에 들어갔는지
     * @param exclusion 빠진 사유. 들어갔으면 null
     */
    public record Member(long recordId, String externalAcquisitionId, String requestId, String kind,
            long resultAmount, Long entryId, Long paymentId, Long requestAmount, boolean counted,
            AcquisitionRules.Exclusion exclusion) {
    }
}

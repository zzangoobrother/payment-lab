package com.paymentlab.settlement.application;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 지급 그룹 하나를 판정하는 데 필요한 사실(설계 5.7 "그룹의 값").
 *
 * @param payout 지급 예정. 없으면 null
 * @param earliestAcquisitionDate 매입 영업일들 가운데 가장 이른 날
 * @param payoutFilesLoaded 매입 영업일들 모두에 그 결제사의 지급 예정 파일이 LOADED
 * @param finalLoaded 매입 영업일들 모두에 FINAL 매입 결과 파일이 LOADED
 * @param ourNet 우리 순매입액. 합산이 넘치면 null
 * @param policyVersion 적용한 정책 버전. 적용할 버전이 없으면 null
 * @param feeRate 그 결제사의 요율. 없으면 null
 * @param depositSum 입금 합계. 합산이 넘치면 null
 */
public record PayoutGroupFacts(PayoutGroupKey key, PayoutView payout, LocalDate earliestAcquisitionDate,
        boolean payoutFilesLoaded, boolean finalLoaded, Long ourNet, String policyVersion, BigDecimal feeRate,
        Long depositSum, LocalDate today, int pendingDueDays) {

    /** 지급 예정 행에서 판정에 쓰는 값. */
    public record PayoutView(long recordId, String status, long netAmount, long feeAmount,
            LocalDate expectedDate) {
    }
}

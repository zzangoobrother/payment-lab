package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.List;

/**
 * 매입 대사 단위(카드 원장 한 줄) 하나의 판정 입력(설계 5.7 매입 대사).
 *
 * @param entryDate          원장 영업일
 * @param request            원장의 매입 청구. 없으면 null
 * @param cancelEntryIdOnLeg 같은 Leg의 취소 원장 ID. 없으면 null
 * @param results            청구와 결제사·requestId가 같은 적재된 매입 결과. 적재 순서다
 * @param today              지금이 속한 영업일
 */
public record AcquisitionFacts(long entryId, long paymentId, String provider, String entryAction,
        LocalDate entryDate, RequestView request, Long cancelEntryIdOnLeg, List<ResultView> results,
        LocalDate today, int acquisitionDueDays) {

    /**
     * 매입 청구.
     *
     * @param sent   결제사가 접수했거나 접수했을 수 있는 청구
     * @param unsent 만들기만 하고 한 번도 보내지 않은 청구
     */
    public record RequestView(AcquisitionKind kind, AcquisitionRequestStatus status, String rejectCode,
            Money amount, LocalDate businessDate, boolean sent, boolean unsent) {
    }

    /**
     * 매입 결과 한 건.
     *
     * @param status             ACQUIRED 또는 REJECTED
     * @param precededSubmission 청구를 보내기 전에 적재된 결과
     */
    public record ResultView(long recordId, String externalAcquisitionId, String kind, Money amount, String status,
            LocalDate acquisitionDate, boolean precededSubmission) {
    }
}

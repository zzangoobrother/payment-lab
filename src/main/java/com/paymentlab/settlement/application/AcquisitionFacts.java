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
 * @param originalExtTxId    청구의 원승인 ID. 원장이 속한 Leg의 승인 시도의 외부 거래 ID다
 * @param request            원장의 매입 청구. 없으면 null
 * @param fullCancelEntryId  같은 Leg가 전액 취소됐으면 마지막 취소 원장 ID. 아니면(부분 취소 포함) null
 * @param results            청구와 결제사·requestId가 같은 적재된 매입 결과. 적재 순서다
 * @param today              지금이 속한 영업일
 */
public record AcquisitionFacts(long entryId, long paymentId, String provider, String entryAction,
        LocalDate entryDate, String originalExtTxId, RequestView request, Long fullCancelEntryId,
        List<ResultView> results, LocalDate today, int acquisitionDueDays) {

    /**
     * 매입 청구.
     *
     * @param sent   결제사가 접수했거나 접수했을 수 있는 청구
     * @param unsent 만들기만 하고 한 번도 보내지 않은 청구
     */
    public record RequestView(AcquisitionKind kind, AcquisitionRequestStatus status, String rejectCode,
            Money amount, boolean sent, boolean unsent) {
    }

    /**
     * 매입 결과 한 건.
     *
     * @param status             ACQUIRED 또는 REJECTED
     * @param precededSubmission 청구를 보내기 전에 적재된 결과
     * @param originalExtTxId    결제사가 알려 준 원승인 ID. V10 이전에 적재한 결과는 null
     * @param payoutGroupId      지급 그룹 ID. ACQUIRED가 아니거나 V10 이전에 적재한 결과는 null
     */
    public record ResultView(long recordId, String externalAcquisitionId, String kind, Money amount, String status,
            LocalDate acquisitionDate, boolean precededSubmission, String originalExtTxId, String payoutGroupId) {
    }
}

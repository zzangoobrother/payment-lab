package com.paymentlab.settlement.application;

import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.List;

/**
 * 승인 대사 단위 하나의 판정 입력(설계 5.7 승인 대사).
 *
 * @param external         같은 키의 적재된 거래 내역 행
 * @param attempt          같은 키의 내부 시도. 없으면 null
 * @param missingFileDates 외부 기록이 있을 수 있는 영업일 중 거래 내역 파일이 적재되지 않은 날. 원장이 없으면 빈 목록
 * @param today            지금이 속한 영업일
 */
public record AuthorizationFacts(AuthKey key, List<ExternalTx> external, InternalAttempt attempt,
        List<LocalDate> missingFileDates, LocalDate today, int pendingDueDays) {

    /**
     * 거래 내역 행 하나.
     *
     * @param originalExtTxId 취소의 원승인 거래 ID. 승인은 null
     */
    public record ExternalTx(long recordId, String extTxId, Money amount, String originalExtTxId,
            LocalDate businessDate) {
    }

    /**
     * 내부 시도와 그 원장.
     *
     * @param authorizationExtTxId 같은 Leg의 승인 원장이 가리키는 시도의 거래 ID
     * @param entryId              원장이 없으면 null
     * @param attemptDate          시도를 만든 영업일
     * @param entryDate            원장 영업일. 원장이 없으면 null
     */
    public record InternalAttempt(long paymentId, String status, Money amount, String extTxId,
            String authorizationExtTxId, Long entryId, LocalDate attemptDate, LocalDate entryDate) {

        public boolean hasEntry() {
            return entryId != null;
        }
    }
}

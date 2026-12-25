package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.SourceType;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 검증을 통과한 원천 파일. 종류에 해당하지 않는 쪽의 행 목록은 비어 있다.
 * 행의 lineNo는 파일의 1부터 센 줄 번호이며, 인용된 줄바꿈이 있으면 그 행이 시작하는 줄이다.
 */
public record ParsedSourceFile(SourceType type, String source, LocalDate businessDate, Completeness completeness,
        List<TransactionRow> transactions, List<AcquisitionRow> acquisitions, List<PayoutRow> payouts,
        List<DepositRow> deposits) {

    /** 거래 내역 행. originalExtTxId는 CANCEL에만 있고 AUTH는 null이다. */
    public record TransactionRow(int lineNo, String kind, String extTxId, String merchantRequestId,
            String originalExtTxId, long amount, Instant occurredAt) {
    }

    /** 매입 결과 행. rejectCode는 REJECTED에만, payoutGroupId는 ACQUIRED에만 있고 나머지는 null이다. */
    public record AcquisitionRow(int lineNo, String externalAcquisitionId, String requestId, String kind,
            String originalExtTxId, long amount, String status, String rejectCode, Instant acquiredAt,
            LocalDate acquisitionDate, String payoutGroupId) {
    }

    /** 지급 예정 행. netAmount는 음수일 수 있고 status는 SCHEDULED 또는 HELD다. */
    public record PayoutRow(int lineNo, String payoutGroupId, String merchantId, LocalDate expectedDate,
            long netAmount, long feeAmount, String currency, String status) {
    }

    /** 은행 입금 행. payoutRef는 형식을 검증하지 않은 값이다. */
    public record DepositRow(int lineNo, String bankTransactionId, String payoutRef, LocalDate actualDate,
            long amount) {
    }
}

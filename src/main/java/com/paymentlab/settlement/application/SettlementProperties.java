package com.paymentlab.settlement.application;

import java.time.Duration;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.util.unit.DataSize;

/**
 * 정산 설정(settlement.*, 설계 5.10).
 *
 * @param businessZone       영업일 시간대
 * @param merchantId         단일 가맹점 ID
 * @param acquisitionDueDays 매입 기한(청구 영업일 + N일)
 * @param pendingDueDays     내부 미확정, 거래 내역 파일 미도착의 대기 기한
 * @param importFile         파일 적재 설정(settlement.import.*)
 * @param job                작업 실행 설정(settlement.job.*)
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(
        @DefaultValue("Asia/Seoul") ZoneId businessZone,
        @DefaultValue("M001") String merchantId,
        @DefaultValue("1") int acquisitionDueDays,
        @DefaultValue("1") int pendingDueDays,
        @Name("import") @DefaultValue Import importFile,
        @DefaultValue Job job) {

    private static final int MERCHANT_ID_MAX_LENGTH = 32;

    public SettlementProperties {
        if (merchantId.isBlank() || merchantId.length() > MERCHANT_ID_MAX_LENGTH) {
            throw new IllegalArgumentException("settlement.merchant-id: 1~32자여야 합니다");
        }
        if (acquisitionDueDays < 0) {
            throw new IllegalArgumentException("settlement.acquisition-due-days: 음수일 수 없습니다");
        }
        if (pendingDueDays < 0) {
            throw new IllegalArgumentException("settlement.pending-due-days: 음수일 수 없습니다");
        }
    }

    /**
     * @param chunkSize    적재 트랜잭션당 행 수
     * @param maxFileBytes 파일 크기 상한
     */
    public record Import(@DefaultValue("500") int chunkSize, @DefaultValue("20MB") DataSize maxFileBytes) {

        public Import {
            if (chunkSize < 1) {
                throw new IllegalArgumentException("settlement.import.chunk-size: 1 이상이어야 합니다");
            }
            if (maxFileBytes.toBytes() <= 0) {
                throw new IllegalArgumentException("settlement.import.max-file-bytes: 양수여야 합니다");
            }
        }
    }

    /** @param lease 작업 실행 lease */
    public record Job(@DefaultValue("10m") Duration lease) {

        public Job {
            if (lease.isZero() || lease.isNegative()) {
                throw new IllegalArgumentException("settlement.job.lease: 양수여야 합니다");
            }
        }
    }
}

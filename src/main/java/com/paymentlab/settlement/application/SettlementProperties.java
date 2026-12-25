package com.paymentlab.settlement.application;

import java.time.Duration;
import java.time.ZoneId;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.util.unit.DataSize;

/**
 * 정산 설정(settlement.*, 설계 5.10).
 *
 * @param businessZone       영업일 시간대
 * @param merchantId         단일 가맹점 ID
 * @param bankAccountRef     입금 파일을 받는 단일 은행 계좌 참조
 * @param acquisitionDueDays 매입 기한(원장 영업일 + N일)
 * @param pendingDueDays     내부 미확정, 원천 파일 미도착의 대기 기한
 * @param importFile         파일 적재 설정(settlement.import.*)
 * @param job                작업 실행 설정(settlement.job.*)
 * @param close              영업일 마감 설정(settlement.close.*)
 * @param submit             매입 청구 전송 설정(settlement.submit.*)
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(
        @DefaultValue("Asia/Seoul") ZoneId businessZone,
        @DefaultValue("M001") String merchantId,
        @DefaultValue("BANK-001") String bankAccountRef,
        @DefaultValue("1") int acquisitionDueDays,
        @DefaultValue("1") int pendingDueDays,
        @Name("import") @DefaultValue Import importFile,
        @DefaultValue Job job,
        @DefaultValue Close close,
        @DefaultValue Submit submit) {

    private static final int MERCHANT_ID_MAX_LENGTH = 32;
    /** 입금 상충 이슈의 source_ref가 길이 제한을 넘지 않게 짧고 인코딩이 필요 없는 값만 받는다. */
    private static final Pattern BANK_ACCOUNT_REF = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    /** 설정 바인딩은 이 생성자를 쓴다. */
    @ConstructorBinding
    public SettlementProperties {
        if (merchantId.isBlank() || merchantId.length() > MERCHANT_ID_MAX_LENGTH) {
            throw new IllegalArgumentException("settlement.merchant-id: 1~32자여야 합니다");
        }
        if (!BANK_ACCOUNT_REF.matcher(bankAccountRef).matches()) {
            throw new IllegalArgumentException("settlement.bank-account-ref: 영문·숫자·-·_ 1~32자여야 합니다");
        }
        if (acquisitionDueDays < 0) {
            throw new IllegalArgumentException("settlement.acquisition-due-days: 음수일 수 없습니다");
        }
        if (pendingDueDays < 0) {
            throw new IllegalArgumentException("settlement.pending-due-days: 음수일 수 없습니다");
        }
    }

    /** 마감과 청구 전송 설정을 기본값으로 둔다. */
    public SettlementProperties(ZoneId businessZone, String merchantId, String bankAccountRef,
            int acquisitionDueDays, int pendingDueDays, Import importFile, Job job) {
        this(businessZone, merchantId, bankAccountRef, acquisitionDueDays, pendingDueDays, importFile, job,
                new Close(20), new Submit(5));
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

    /**
     * @param lease        작업 실행 lease
     * @param asyncThreads 비동기 실행기의 스레드 수. 동시에 받는 비동기 작업의 상한이다
     */
    public record Job(@DefaultValue("10m") Duration lease, @DefaultValue("2") int asyncThreads) {

        private static final int DEFAULT_ASYNC_THREADS = 2;

        /** 설정 바인딩은 이 생성자를 쓴다. */
        @ConstructorBinding
        public Job {
            if (lease.isZero() || lease.isNegative()) {
                throw new IllegalArgumentException("settlement.job.lease: 양수여야 합니다");
            }
            if (asyncThreads < 1) {
                throw new IllegalArgumentException("settlement.job.async-threads: 1 이상이어야 합니다");
            }
        }

        /** 비동기 스레드 수를 기본값으로 둔다. */
        public Job(Duration lease) {
            this(lease, DEFAULT_ASYNC_THREADS);
        }
    }

    /** @param chunkSize 마감 청크 트랜잭션 하나가 처리하는 대상 수 */
    public record Close(@DefaultValue("20") int chunkSize) {

        public Close {
            if (chunkSize < 1) {
                throw new IllegalArgumentException("settlement.close.chunk-size: 1 이상이어야 합니다");
            }
        }
    }

    /** @param haltAfterUnresponsive 연속 무응답이 이 건수에 닿으면 청구 작업을 멈춘다 */
    public record Submit(@DefaultValue("5") int haltAfterUnresponsive) {

        public Submit {
            if (haltAfterUnresponsive < 1) {
                throw new IllegalArgumentException("settlement.submit.halt-after-unresponsive: 1 이상이어야 합니다");
            }
        }
    }
}

package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;

/** 원천 파일 한 건의 조회 응답. 원본 바이트와 그 해시는 담지 않는다. */
public record SourceFileView(long id, String type, String source, LocalDate businessDate, String status,
        String rejectReason, String completeness, int rowCount, int insertedCount, int duplicateCount,
        int conflictCount, String importedBy, Instant createdAt, Instant completedAt, Instant reconciledAt,
        Instant downloadedAt) {
}

package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.ImportFileStatus;

/**
 * 파일 하나의 적재 결과.
 *
 * @param alreadyKnown 이번 내용의 파일이 이미 LOADED여서 저장된 건수를 돌려준 경우
 */
public record ImportSummary(long importFileId, ImportFileStatus status, int inserted, int duplicates, int conflicts,
        boolean alreadyKnown) {
}

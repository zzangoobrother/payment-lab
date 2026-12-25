package com.paymentlab.settlement.application;

import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * 실패한 파일 하나의 요약(4d 설계 5.6 "실패 상세"). 날짜, 숫자 ID, 정해진 이름만 담는다.
 *
 * @param businessDate 실패한 그 파일의 영업일. 작업의 영업일이 아니다
 * @param reason       사유 이름
 * @param importFileId 파일 행의 ID. 없으면 null
 */
public record FailureNote(LocalDate businessDate, String reason, Long importFileId, Phase phase) {

    public enum Phase {
        LOAD,
        PRECOMPLETION,
        REVALIDATION
    }

    private static final Pattern REASON_NAME = Pattern.compile("[A-Z0-9_]{1,40}");

    /** 사유가 정해진 이름의 모양이 아니면 외부 값이 섞였을 수 있으므로 OTHER로 적는다. */
    public String text() {
        StringBuilder text = new StringBuilder("date=").append(businessDate)
                .append(" reason=")
                .append(reason != null && REASON_NAME.matcher(reason).matches() ? reason : "OTHER");
        if (importFileId != null) {
            text.append(" file=").append(importFileId);
        }
        if (phase != Phase.LOAD) {
            text.append(" phase=").append(phase);
        }
        return text.toString();
    }
}

package com.paymentlab.settlement.application;

import java.util.ArrayList;
import java.util.List;

/** 한 실행에서 실패한 파일들을 모은다. 본문이 여러 스레드를 써도 안전하다. */
public class RunFailures {

    /** settlement_job_run.failure_detail 컬럼 길이. */
    private static final int MAX_DETAIL_LENGTH = 255;

    private final List<FailureNote> notes = new ArrayList<>();

    public synchronized void add(FailureNote note) {
        notes.add(note);
    }

    /** 더한 순서대로 ';'로 잇는다. 길이를 넘기는 노트부터는 버린다. 노트가 없으면 null. */
    public synchronized String detail() {
        StringBuilder detail = new StringBuilder();
        for (FailureNote note : notes) {
            String text = note.text();
            int separator = detail.isEmpty() ? 0 : 1;
            if (detail.length() + separator + text.length() > MAX_DETAIL_LENGTH) {
                break;
            }
            if (separator > 0) {
                detail.append(';');
            }
            detail.append(text);
        }
        return detail.isEmpty() ? null : detail.toString();
    }
}

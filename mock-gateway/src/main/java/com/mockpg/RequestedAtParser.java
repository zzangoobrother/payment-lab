package com.mockpg;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * 요청 시각 해석을 한 곳에 둔다. ISO-8601 UTC(예: 2026-12-16T01:00:00.123456Z)만 받고,
 * 숫자 epoch·RFC 1123·빈 문자열 등은 모두 거부한다.
 * 잘못 해석된 과거 시각이 미처리 기록을 만들어 이후 승인을 막는 일을 입구에서 차단한다.
 */
final class RequestedAtParser {

    private RequestedAtParser() {
    }

    /** 해석할 수 없으면 null을 돌려준다. */
    static Instant parseOrNull(String text) {
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}

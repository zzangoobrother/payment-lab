package com.paymentlab.settlement.domain;

import java.util.Arrays;
import java.util.List;

/**
 * 이슈의 source_ref(설계 5.7). 접두와 구성 요소를 ':'로 잇고, 요소 안의 '%'와 ':'는 %25, %3A로 바꿔
 * 서로 다른 키가 같은 문자열이 되지 않게 한다.
 */
public final class SourceRef {

    /** reconciliation_issue.source_ref 컬럼 길이. */
    private static final int MAX_LENGTH = 400;

    private SourceRef() {
    }

    public static String of(String prefix, Object... parts) {
        StringBuilder ref = new StringBuilder(prefix);
        for (Object part : parts) {
            ref.append(':').append(String.valueOf(part).replace("%", "%25").replace(":", "%3A"));
        }
        if (ref.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("source_ref가 " + MAX_LENGTH + "자를 넘습니다: " + ref.length());
        }
        return ref.toString();
    }

    /** of의 역. 접두를 첫 요소로 하는 원래 값 목록을 돌려준다. */
    public static List<String> parts(String ref) {
        return Arrays.stream(ref.split(":", -1))
                .map(part -> part.replace("%3A", ":").replace("%25", "%"))
                .toList();
    }
}

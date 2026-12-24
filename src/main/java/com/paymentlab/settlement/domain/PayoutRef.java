package com.paymentlab.settlement.domain;

import java.util.Optional;

/**
 * 입금이 지급 그룹을 가리키는 참조 {provider}:{payoutGroupId}(설계 5.4). 요소 안의 '%'와 ':'는 source_ref처럼
 * %25, %3A로 바꾼다. 은행이 준 값은 검증 없이 적재하므로 해석은 어떤 입력에도 실패를 던지지 않는다.
 */
public final class PayoutRef {

    public record Key(String provider, String payoutGroupId) {
    }

    private PayoutRef() {
    }

    public static String of(String provider, String payoutGroupId) {
        return encode(provider) + ":" + encode(payoutGroupId);
    }

    /** 요소가 정확히 둘이고 둘 다 올바를 때만 값이 있다. */
    public static Optional<Key> parse(String payoutRef) {
        if (payoutRef == null) {
            return Optional.empty();
        }
        String[] parts = payoutRef.split(":", -1);
        if (parts.length != 2 || !isPart(parts[0]) || !isPart(parts[1])) {
            return Optional.empty();
        }
        return Optional.of(new Key(decode(parts[0]), decode(parts[1])));
    }

    /** 비어 있지 않고, '%'는 %25와 %3A로만 쓰인 요소인지 본다. */
    private static boolean isPart(String part) {
        // 지우지 않고 다른 글자로 바꾼다. 지우면 앞뒤가 붙어 새 이스케이프가 생길 수 있다
        return !part.isEmpty() && part.replace("%25", "_").replace("%3A", "_").indexOf('%') < 0;
    }

    private static String encode(String part) {
        return part.replace("%", "%25").replace(":", "%3A");
    }

    private static String decode(String part) {
        return part.replace("%3A", ":").replace("%25", "%");
    }
}

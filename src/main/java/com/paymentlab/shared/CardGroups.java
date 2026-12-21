package com.paymentlab.shared;

import java.util.regex.Pattern;

/** 카드 그룹 값의 형식. API 요청 검증과 라우팅 정책 적재가 같은 규칙을 쓴다. */
public final class CardGroups {

    /** 대문자·숫자·밑줄 1~16자. Bean Validation 어노테이션에서도 쓰므로 상수 문자열이다. */
    public static final String REGEX = "^[A-Z0-9_]{1,16}$";

    private static final Pattern PATTERN = Pattern.compile(REGEX);

    private CardGroups() {
    }

    public static boolean isValid(String cardGroup) {
        return cardGroup != null && PATTERN.matcher(cardGroup).matches();
    }
}

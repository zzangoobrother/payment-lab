package com.paymentlab.shared;

/**
 * 라우팅 정책 버전의 형식 규칙. 정책 적재(gateway.routing)와 승인 시도 생성(payment.domain)이 함께 쓴다.
 */
public final class RoutePolicyVersions {

    /** route_policy_version.version 컬럼 길이. */
    public static final int MAX_LENGTH = 32;

    private RoutePolicyVersions() {
    }

    /** 공백이 아닌 32자 이하 문자열이면 유효하다. */
    public static boolean isValid(String version) {
        return version != null && !version.isBlank() && version.length() <= MAX_LENGTH;
    }

    /** 유효하지 않으면 입력값을 담지 않은 고정 메시지로 거부한다. */
    public static void requireValid(String version) {
        if (!isValid(version)) {
            throw new IllegalArgumentException("라우팅 정책 버전은 공백 아닌 " + MAX_LENGTH + "자 이하여야 합니다");
        }
    }
}

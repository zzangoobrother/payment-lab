package com.paymentlab.gateway.adapter;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 결제사 연동 설정. 값이 없으면 기본값을 채우고, 잘못된 값은 기동 시점에 거부한다.
 * connectFailureAsNotSent가 true(기본)면 승인 요청의 연결 성립 전 실패를 "보내지 않음"으로 분류한다.
 * 오류 메시지에는 문제 설정의 속성 경로만 담고 설정값(URL 등)은 담지 않는다.
 */
@ConfigurationProperties("payment.gateway")
public record GatewayProperties(String defaultProvider, Map<String, Provider> providers,
        @DefaultValue("true") boolean connectFailureAsNotSent) {

    /** payment_attempt.provider 컬럼(VARCHAR(16))에 들어가므로 최대 16자. */
    static final int MAX_PROVIDER_NAME_LENGTH = 16;

    public GatewayProperties {
        if (defaultProvider == null || defaultProvider.isBlank()) {
            defaultProvider = "A";
        }
        requireProviderName(defaultProvider, "payment.gateway.default-provider");
        providers = providers == null ? Map.of() : Map.copyOf(providers);
        providers.forEach((name, provider) -> {
            requireProviderName(name, "payment.gateway.providers");
            provider.validate("payment.gateway.providers." + name);
        });
    }

    /** 원장 참조("CANCEL:" + provider + ":" + extTxId)가 승인 참조와 겹치지 않도록 콜론을 금지한다. */
    private static final Pattern PROVIDER_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,16}$");

    /** 취소 원장 참조의 접두사와 같아 예약한다(대소문자 무시). */
    private static final String RESERVED_PROVIDER_NAME = "CANCEL";

    private static void requireProviderName(String name, String property) {
        if (name == null || name.isBlank() || name.length() > MAX_PROVIDER_NAME_LENGTH) {
            throw new IllegalArgumentException(property + ": 결제사 이름은 공백일 수 없고 최대 "
                    + MAX_PROVIDER_NAME_LENGTH + "자입니다 (길이=" + (name == null ? 0 : name.length()) + ")");
        }
        if (!PROVIDER_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException(property
                    + ": 결제사 이름은 영문자·숫자·밑줄·하이픈만 쓸 수 있습니다 (콜론 금지)");
        }
        if (RESERVED_PROVIDER_NAME.equalsIgnoreCase(name)) {
            throw new IllegalArgumentException(property + ": 예약된 결제사 이름입니다");
        }
    }

    public record Provider(URI baseUrl, Duration connectTimeout, Duration readTimeout) {

        public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofMillis(300);
        public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(2);

        public Provider {
            connectTimeout = connectTimeout == null ? DEFAULT_CONNECT_TIMEOUT : connectTimeout;
            readTimeout = readTimeout == null ? DEFAULT_READ_TIMEOUT : readTimeout;
        }

        /** 결제사 항목 하나를 검증한다. prefix는 오류 메시지에 쓸 속성 경로다. */
        void validate(String prefix) {
            if (baseUrl == null || !baseUrl.isAbsolute() || baseUrl.getHost() == null
                    || !("http".equalsIgnoreCase(baseUrl.getScheme())
                            || "https".equalsIgnoreCase(baseUrl.getScheme()))) {
                throw new IllegalArgumentException(prefix + ".base-url: 호스트가 있는 http 또는 https 절대 URI여야 합니다");
            }
            if (connectTimeout.isZero() || connectTimeout.isNegative()) {
                throw new IllegalArgumentException(prefix + ".connect-timeout: 양수여야 합니다");
            }
            if (readTimeout.isZero() || readTimeout.isNegative()) {
                throw new IllegalArgumentException(prefix + ".read-timeout: 양수여야 합니다");
            }
        }
    }
}

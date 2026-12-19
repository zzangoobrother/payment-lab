package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.ops.application.OpsProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * /v1/ops/** 인증. X-Ops-Token을 설정값과 상수 시간으로 비교하고 X-Operator-Id 형식을 검사한다.
 * 토큰은 공백을 제거하지 않고 비교하며, 설정값이 비어 있으면 모든 요청을 거부한다. 토큰 값은 로그·예외에 남기지 않는다.
 */
public class OpsAuthInterceptor implements HandlerInterceptor {

    static final String TOKEN_HEADER = "X-Ops-Token";
    static final String OPERATOR_HEADER = "X-Operator-Id";
    private static final Pattern OPERATOR_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final byte[] expectedToken;

    public OpsAuthInterceptor(OpsProperties properties) {
        this.expectedToken = properties.token() == null ? new byte[0]
                : properties.token().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = request.getHeader(TOKEN_HEADER);
        String operatorId = request.getHeader(OPERATOR_HEADER);
        // 설정이 비어 있으면 어떤 헤더도 통과시키지 않는다
        boolean tokenMatches = expectedToken.length > 0 && token != null
                && MessageDigest.isEqual(expectedToken, token.getBytes(StandardCharsets.UTF_8));
        boolean operatorValid = operatorId != null && OPERATOR_ID.matcher(operatorId).matches();
        if (!tokenMatches || !operatorValid) {
            throw new OpsException(OpsErrorCode.OPS_UNAUTHORIZED);
        }
        return true;
    }
}

package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

/**
 * /v1/ops/** 인증. X-Ops-Token을 설정값과 상수 시간으로 비교하고 X-Operator-Id 형식을 검사한다.
 * 토큰은 공백을 제거하지 않고 비교하며, 설정값이 비어 있으면 모든 요청을 거부한다. 토큰 값은 로그·예외에 남기지 않는다.
 */
public class OpsAuthInterceptor implements HandlerInterceptor {

    static final String TOKEN_HEADER = "X-Ops-Token";
    static final String OPERATOR_HEADER = "X-Operator-Id";
    /** 검증을 통과한 운영자 ID를 컨트롤러에 넘기는 요청 속성 이름. 토큰은 속성에 담지 않는다. */
    static final String OPERATOR_ATTRIBUTE = "com.paymentlab.ops.operatorId";
    private static final Pattern OPERATOR_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final byte[] expectedToken;
    private final JsonMapper jsonMapper;

    public OpsAuthInterceptor(OpsProperties properties, JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
        this.expectedToken = properties.token() == null ? new byte[0]
                : properties.token().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 두 헤더 모두 정확히 한 번만 와야 한다. 중복 값은 검증한 값과 이후 바인딩되는 값이 달라질 수 있다
        String token = singleValue(request, TOKEN_HEADER);
        String operatorId = singleValue(request, OPERATOR_HEADER);
        // 설정이 비어 있으면 어떤 헤더도 통과시키지 않는다
        boolean tokenMatches = expectedToken.length > 0 && token != null
                && MessageDigest.isEqual(expectedToken, token.getBytes(StandardCharsets.UTF_8));
        boolean operatorValid = operatorId != null && OPERATOR_ID.matcher(operatorId).matches();
        if (!tokenMatches || !operatorValid) {
            // 매칭 컨트롤러가 없는 경로(정적 리소스 핸들러)에서는 컨트롤러 예외 처리기가 동작하지 않으므로 직접 401을 쓴다
            writeUnauthorized(response);
            return false;
        }
        request.setAttribute(OPERATOR_ATTRIBUTE, operatorId);
        return true;
    }

    private void writeUnauthorized(HttpServletResponse response) {
        ProblemDetail body = OpsProblems.body(OpsErrorCode.OPS_UNAUTHORIZED);
        response.setStatus(body.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        try {
            jsonMapper.writeValue(response.getOutputStream(), body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 헤더 값이 정확히 하나일 때만 그 값을, 없거나 여러 개면 null을 돌려준다. */
    private static String singleValue(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        return values.size() == 1 ? values.get(0) : null;
    }
}

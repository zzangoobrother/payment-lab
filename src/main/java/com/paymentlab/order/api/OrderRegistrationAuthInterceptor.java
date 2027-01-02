package com.paymentlab.order.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 등록 API의 인증. X-Service-Token을 설정값과 상수 시간으로 비교한다. 헤더는 정확히 한 번만 와야 한다.
 * 설정값이 비어 있으면 모든 요청을 거부한다. 비밀값은 로그·예외에 남기지 않는다.
 */
class OrderRegistrationAuthInterceptor implements HandlerInterceptor {

    private static final String TOKEN_HEADER = "X-Service-Token";

    private final byte[] expected;
    private final JsonMapper jsonMapper;

    OrderRegistrationAuthInterceptor(String configured, JsonMapper jsonMapper) {
        this.expected = configured == null || configured.isBlank() ? new byte[0]
                : configured.getBytes(StandardCharsets.UTF_8);
        this.jsonMapper = jsonMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        List<String> values = Collections.list(request.getHeaders(TOKEN_HEADER));
        if (expected.length > 0 && values.size() == 1
                && MessageDigest.isEqual(expected, values.get(0).getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        // 매칭 컨트롤러가 없는 경로에서는 컨트롤러 예외 처리기가 동작하지 않으므로 직접 401을 쓴다
        ProblemDetail body = OrderRegistrationController.problem(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                "호출자 인증에 실패했습니다");
        response.setStatus(body.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        try {
            jsonMapper.writeValue(response.getOutputStream(), body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return false;
    }
}

package com.paymentlab.payment.api;

import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.ClientProperties;
import com.paymentlab.payment.domain.PaymentErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

/**
 * /v1/payments/** 인증. X-Client-Token이 어느 채널의 비밀값과 같은지로 호출자의 종류를 정하고,
 * 그 종류의 신원 헤더로 {@link Caller}를 만든다. 비밀값과 헤더 값은 로그·예외에 남기지 않는다.
 */
public class ClientAuthInterceptor implements HandlerInterceptor {

    static final String TOKEN_HEADER = "X-Client-Token";
    static final String MEMBER_HEADER = "X-Member-Id";
    static final String TERMINAL_HEADER = "X-Terminal-Id";
    /** 검증을 통과한 {@link Caller}를 컨트롤러에 넘기는 요청 속성 이름. */
    static final String CALLER_ATTRIBUTE = "com.paymentlab.payment.caller";
    private static final Pattern MEMBER_ID = Pattern.compile("[1-9][0-9]{0,18}");

    private final byte[] onlineToken;
    private final byte[] posToken;
    private final JsonMapper jsonMapper;

    public ClientAuthInterceptor(ClientProperties properties, JsonMapper jsonMapper) {
        this.onlineToken = expected(properties.onlineToken());
        this.posToken = expected(properties.posToken());
        this.jsonMapper = jsonMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 신원을 표준 Authorization이 아닌 자체 헤더로 받아 공유 캐시는 호출자를 구분하지 못한다.
        // 한 호출자의 응답(남에게 준 404 포함)이 다른 호출자에게 가지 않도록 401을 포함한 모든 응답을 저장 금지한다
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        Caller caller = callerOf(request);
        if (caller == null) {
            // 매칭 컨트롤러가 없는 경로에서는 컨트롤러 예외 처리기가 동작하지 않으므로 직접 401을 쓴다
            writeUnauthorized(response);
            return false;
        }
        request.setAttribute(CALLER_ATTRIBUTE, caller);
        return true;
    }

    /** 인증에 실패하면 null. 어느 헤더가 문제인지는 구분하지 않는다. */
    private Caller callerOf(HttpServletRequest request) {
        // 개수를 먼저 본다. 둘 이상이면 종류와 상관없이 거부하고, "없음"은 0개일 때뿐이다
        List<String> tokens = values(request, TOKEN_HEADER);
        List<String> memberIds = values(request, MEMBER_HEADER);
        List<String> terminalIds = values(request, TERMINAL_HEADER);
        if (tokens.size() != 1 || memberIds.size() > 1 || terminalIds.size() > 1) {
            return null;
        }
        byte[] token = tokens.get(0).getBytes(StandardCharsets.UTF_8);
        // 먼저 맞아도 나머지를 비교한다
        boolean online = matches(onlineToken, token);
        boolean pos = matches(posToken, token);
        if (online && memberIds.size() == 1 && terminalIds.isEmpty()) {
            return member(memberIds.get(0));
        }
        if (pos && terminalIds.size() == 1 && memberIds.isEmpty()) {
            return terminal(terminalIds.get(0));
        }
        return null;
    }

    private static Caller member(String value) {
        if (!MEMBER_ID.matcher(value).matches()) {
            return null;
        }
        try {
            return new Caller.Member(Long.parseLong(value));
        } catch (NumberFormatException e) {
            // 19자리 중 long 범위를 넘는 값
            return null;
        }
    }

    private static Caller terminal(String value) {
        try {
            return new Caller.Terminal(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 공백뿐인 설정은 빈 배열로 두어 어떤 값과도 맞지 않게 한다. */
    private static byte[] expected(String configured) {
        return configured == null || configured.isBlank() ? new byte[0]
                : configured.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean matches(byte[] expected, byte[] actual) {
        return expected.length > 0 && MessageDigest.isEqual(expected, actual);
    }

    private static List<String> values(HttpServletRequest request, String name) {
        return Collections.list(request.getHeaders(name));
    }

    private void writeUnauthorized(HttpServletResponse response) {
        ProblemDetail body = PaymentProblems.body(PaymentErrorCode.UNAUTHENTICATED);
        response.setStatus(body.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        try {
            jsonMapper.writeValue(response.getOutputStream(), body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

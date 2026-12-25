package com.paymentlab.support;

import com.paymentlab.payment.application.Caller;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** 결제 API를 부르는 테스트의 호출자 신원 도우미. */
public final class TestCallers {

    /** {@link TestOrders}가 만드는 주문의 회원. */
    public static final Caller MEMBER = new Caller.Member(1);

    private TestCallers() {
    }

    public static Caller member(long memberId) {
        return new Caller.Member(memberId);
    }

    public static Caller terminal(String terminalId) {
        return new Caller.Terminal(terminalId);
    }

    /** MockMvc 요청에 호출자의 신원 헤더를 더한다. */
    public static RequestPostProcessor as(Caller caller) {
        String[] headers = headers(caller);
        return request -> {
            for (int i = 0; i < headers.length; i += 2) {
                request.addHeader(headers[i], headers[i + 1]);
            }
            return request;
        };
    }

    /** {@code HttpRequest.Builder.headers}에 넘기는 이름·값 쌍. */
    public static String[] headers(Caller caller) {
        return switch (caller) {
            case Caller.Member member -> new String[] {"X-Client-Token", IntegrationTest.ONLINE_TOKEN,
                    "X-Member-Id", String.valueOf(member.memberId())};
            case Caller.Terminal terminal -> new String[] {"X-Client-Token", IntegrationTest.POS_TOKEN,
                    "X-Terminal-Id", terminal.terminalId()};
        };
    }
}

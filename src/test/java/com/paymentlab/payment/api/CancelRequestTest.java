package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 앞단이 본문을 먼저 읽어 스트림이 비어 있어도 전체 취소로 보지 않는다. 컨테이너 설정(multipart 처리)과 상관없이
 * 지켜야 하므로 읽을 것이 남지 않은 요청을 직접 만들어 확인한다.
 */
class CancelRequestTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    /** 본문은 이미 비었고 헤더만 남은 요청. */
    private static MockHttpServletRequest drained(String contentType, long contentLength) {
        MockHttpServletRequest request = new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() {
                return contentLength;
            }
        };
        request.setContentType(contentType);
        return request;
    }

    private List<String> itemRefsOf(MockHttpServletRequest request) throws IOException {
        return CancelRequest.itemRefsOf(request, jsonMapper);
    }

    private void assertInvalid(MockHttpServletRequest request) {
        assertThatThrownBy(() -> itemRefsOf(request))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.INVALID_REQUEST));
    }

    @Test
    void drainedMultipartBodyIsRejected() {
        // chunked는 길이를 알리지 않는다(-1)
        assertInvalid(drained("multipart/form-data; boundary=xx", -1));
        assertInvalid(drained("Multipart/Mixed; boundary=xx", -1));
        assertInvalid(drained("multipart/form-data; boundary=xx", 0));
    }

    @Test
    void emptyStreamWithDeclaredLengthIsRejected() {
        assertInvalid(drained("application/json", 10));
        assertInvalid(drained(null, 10));
    }

    @Test
    void drainedFormBodyOfUnknownLengthIsRejected() {
        // chunked 폼 본문은 앞단의 파라미터 읽기가 먼저 소비할 수 있다
        assertInvalid(drained("application/x-www-form-urlencoded", -1));
        assertInvalid(drained("Application/X-WWW-Form-Urlencoded;charset=UTF-8", -1));
    }

    private static MockHttpServletRequest json(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test
    void unpairedSurrogateItemRefIsRejected() {
        // UTF-8로 바꾸면 "?"가 되어 품목 "?"의 요청과 해시가 같아진다
        assertInvalid(json("{\"itemRefs\":[\"\\uD800\"]}"));
        assertInvalid(json("{\"itemRefs\":[\"A\\uDC00\"]}"));
        assertInvalid(json("{\"itemRefs\":[\"\\uDC00\\uD800\"]}"));
    }

    @Test
    void surrogatePairItemRefIsAccepted() throws IOException {
        assertThat(itemRefsOf(json("{\"itemRefs\":[\"\\uD83D\\uDE00\"]}")))
                .containsExactly("\uD83D\uDE00");
    }

    @Test
    void absentBodyMeansEverything() throws IOException {
        assertThat(itemRefsOf(drained(null, -1))).isNull();
        assertThat(itemRefsOf(drained(null, 0))).isNull();
        assertThat(itemRefsOf(drained("application/json", 0))).isNull();
        assertThat(itemRefsOf(drained("application/x-www-form-urlencoded", 0))).isNull();
    }
}

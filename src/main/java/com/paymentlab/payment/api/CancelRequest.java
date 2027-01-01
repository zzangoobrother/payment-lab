package com.paymentlab.payment.api;

import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 품목을 골라 취소하는 요청 본문.
 * 본문이 0바이트일 때만 남은 것 전부의 취소다. {@code @RequestBody(required = false)}는 {@code null}이나 공백뿐인
 * 본문도 "없음"으로 넘겨 전액 취소가 되므로 원본 바이트를 직접 읽는다.
 * 읽은 것이 0바이트여도 앞단이 먼저 읽었을 수 있다(multipart 처리, 폼 파라미터를 읽는 필터 등). 그래서 본문이
 * 있었다는 흔적(multipart 형식, 0보다 큰 Content-Length)이 있으면 거절하고, 정말 없었을 때만 전체 취소로 본다.
 */
record CancelRequest(List<String> itemRefs) {

    /** 품목 100개를 모두 유니코드 이스케이프로 보내도 남는 크기. 넘으면 읽지 않고 거절한다. */
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private static final int MAX_ITEMS = 100;
    private static final int MAX_ITEM_REF_LENGTH = 64;

    /** 본문이 없으면 null, 있으면 검증한 품목 목록을 돌려준다. 빈 목록은 돌려주지 않는다. */
    static List<String> itemRefsOf(HttpServletRequest request, JsonMapper jsonMapper) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length == 0) {
            if (isMultipart(request.getContentType()) || request.getContentLengthLong() > 0) {
                throw invalid();
            }
            return null;
        }
        if (body.length > MAX_BODY_BYTES || !isJson(request.getContentType())) {
            throw invalid();
        }
        CancelRequest parsed;
        try {
            // 오타 난 필드를 조용히 버리지 않는다
            parsed = jsonMapper.readerFor(CancelRequest.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(body);
        } catch (JacksonException e) {
            throw invalid();
        }
        if (parsed == null || !parsed.isValid()) {
            throw invalid();
        }
        return parsed.itemRefs();
    }

    private static boolean isMultipart(String contentType) {
        String prefix = "multipart/";
        return contentType != null && contentType.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private boolean isValid() {
        return itemRefs != null && !itemRefs.isEmpty() && itemRefs.size() <= MAX_ITEMS
                && itemRefs.stream().allMatch(CancelRequest::isValidRef)
                && new HashSet<>(itemRefs).size() == itemRefs.size();
    }

    private static boolean isValidRef(String itemRef) {
        // order_item.item_ref VARCHAR(64)와 같이 문자 수로 센다
        return Objects.nonNull(itemRef) && !itemRef.isBlank()
                && itemRef.codePointCount(0, itemRef.length()) <= MAX_ITEM_REF_LENGTH;
    }

    private static PaymentException invalid() {
        return new PaymentException(PaymentErrorCode.INVALID_REQUEST, "취소 요청 본문이 올바르지 않습니다");
    }
}

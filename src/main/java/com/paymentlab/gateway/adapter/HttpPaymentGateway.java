package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.gateway.port.PaymentGateway;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mock Gateway 계약(POST /v1/authorizations)을 호출하는 어댑터.
 * 상태 코드, Content-Type, 본문을 메시지 변환기에 맡기지 않고 직접 검증하며,
 * HTTP 200과 검증된 APPROVED/DECLINED 본문만 확정 결과로 취급한다. 나머지는 모두 사유가 붙은 Unknown이다.
 * 로그에는 요청 ID, 사유, 예외 타입만 남긴다(본문·예외 메시지·authToken 금지).
 */
public class HttpPaymentGateway implements PaymentGateway {

    static final String REASON_COMMUNICATION = "COMMUNICATION_ERROR";
    static final String REASON_HTTP_STATUS = "UNEXPECTED_HTTP_STATUS";
    static final String REASON_CONTENT_TYPE = "INVALID_CONTENT_TYPE";
    static final String REASON_EMPTY_BODY = "EMPTY_BODY";
    static final String REASON_MALFORMED_BODY = "MALFORMED_BODY";
    static final String REASON_FIELD_TYPE = "INVALID_FIELD_TYPE";
    static final String REASON_REQUEST_ID = "REQUEST_ID_MISMATCH";
    static final String REASON_UNKNOWN_STATUS = "UNKNOWN_STATUS_VALUE";
    static final String REASON_EXT_TX_ID = "INVALID_EXT_TX_ID";
    static final String REASON_DECLINE_CODE = "INVALID_DECLINE_CODE";
    static final String REASON_ENCODING = "INVALID_ENCODING";
    static final String REASON_CONFLICT = "CONFLICTING_RESULT_FIELDS";

    private static final int MAX_EXT_TX_ID_LENGTH = 64;
    private static final Logger log = LoggerFactory.getLogger(HttpPaymentGateway.class);

    /** 어댑터 전용 파서(스레드 안전). 중복 키와 후행 토큰을 거부하며 전역 ObjectMapper와 무관하다. */
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Map<String, RestClient> clientsByProvider;

    public HttpPaymentGateway(Map<String, RestClient> clientsByProvider) {
        this.clientsByProvider = Map.copyOf(clientsByProvider);
    }

    @Override
    public GatewayResult authorize(AuthorizationRequest request) {
        RestClient client = clientsByProvider.get(request.provider());
        if (client == null) {
            // 설정 오류는 장애 분류 대상이 아니라 버그이므로 전파한다
            throw new IllegalStateException("결제사 클라이언트가 설정되지 않았습니다: " + request.provider());
        }
        try {
            GatewayResult result = client.post()
                    .uri("/v1/authorizations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new GatewayRequest(
                            request.merchantRequestId(), request.amount().value(), request.authToken(),
                            request.requestedAt()))
                    .exchange((req, res) -> classify(
                            request,
                            res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE),
                            decodeUtf8(res.getBody().readAllBytes())));
            return logged(request, result);
        } catch (RestClientException e) {
            log.warn("결제사 호출 실패 requestId={} result=UNKNOWN reason={} exception={}",
                    request.merchantRequestId(), REASON_COMMUNICATION, e.getClass().getSimpleName());
            return new Unknown(REASON_COMMUNICATION);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    /**
     * 본문을 엄격한 UTF-8로 디코딩한다. 잘못된 바이트가 대체 문자로 바뀌어 검증을 통과하는 것을 막기 위해
     * 응답마다 새 디코더(스레드 안전하지 않음)를 만들고 오류를 REPORT한다. 실패 시 null을 반환한다.
     */
    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private GatewayResult classify(AuthorizationRequest request, int statusCode, String contentType, String body)
            throws IOException {
        // 200이 아닌 응답(3xx·4xx·5xx 포함)은 본문이 그럴듯해도 판정하지 않는다
        if (statusCode != 200) {
            return new Unknown(REASON_HTTP_STATUS);
        }
        if (!isJson(contentType)) {
            return new Unknown(REASON_CONTENT_TYPE);
        }
        if (body == null) {
            return new Unknown(REASON_ENCODING);
        }
        if (body.isBlank()) {
            return new Unknown(REASON_EMPTY_BODY);
        }
        JsonNode root;
        try {
            root = STRICT_JSON.readTree(body);
        } catch (JacksonException e) {
            return new Unknown(REASON_MALFORMED_BODY);
        }
        if (root == null || !root.isObject()) {
            return new Unknown(REASON_MALFORMED_BODY);
        }
        for (String field : new String[] {"requestId", "status", "extTxId", "declineCode"}) {
            JsonNode node = root.get(field);
            if (node != null && !node.isNull() && !node.isString()) {
                return new Unknown(REASON_FIELD_TYPE);
            }
        }
        String requestId = text(root, "requestId");
        String status = text(root, "status");
        String extTxId = text(root, "extTxId");
        String declineCode = text(root, "declineCode");

        if (!request.merchantRequestId().equals(requestId)) {
            return new Unknown(REASON_REQUEST_ID);
        }
        if ("APPROVED".equals(status)) {
            if (declineCode != null) {
                return new Unknown(REASON_CONFLICT);
            }
            if (extTxId == null || extTxId.isBlank() || extTxId.length() > MAX_EXT_TX_ID_LENGTH) {
                return new Unknown(REASON_EXT_TX_ID);
            }
            return new Approved(extTxId);
        }
        if ("DECLINED".equals(status)) {
            if (extTxId != null) {
                return new Unknown(REASON_CONFLICT);
            }
            if (declineCode == null || declineCode.isBlank()) {
                return new Unknown(REASON_DECLINE_CODE);
            }
            return new Declined(declineCode);
        }
        return new Unknown(REASON_UNKNOWN_STATUS);
    }

    /** 헤더 해석 예외는 여기서만 좁게 처리한다. */
    private static boolean isJson(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        try {
            MediaType type = MediaType.parseMediaType(contentType);
            return type.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)
                    || ("application".equalsIgnoreCase(type.getType())
                            && type.getSubtype().toLowerCase().endsWith("+json"));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || node.isNull() ? null : node.asString();
    }

    private GatewayResult logged(AuthorizationRequest request, GatewayResult result) {
        if (result instanceof Unknown unknown) {
            log.warn("결제사 응답 확정 불가 requestId={} result=UNKNOWN reason={}",
                    request.merchantRequestId(), unknown.reason());
        } else {
            log.info("결제사 응답 requestId={} result={}",
                    request.merchantRequestId(), result.getClass().getSimpleName());
        }
        return result;
    }

    /** HTTP 요청 본문. authToken 원문이 toString으로 새지 않도록 가린다. */
    record GatewayRequest(String requestId, long amount, String authToken, Instant requestedAt) {

        @Override
        public String toString() {
            return "GatewayRequest[requestId=" + requestId + ", amount=" + amount + ", authToken=****, requestedAt=" + requestedAt + "]";
        }
    }
}

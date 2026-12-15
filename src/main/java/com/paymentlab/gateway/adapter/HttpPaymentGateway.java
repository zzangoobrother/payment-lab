package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.gateway.port.PaymentGateway;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Mock Gateway 계약(POST /v1/authorizations)을 호출하는 어댑터.
 * HTTP 200과 검증된 APPROVED/DECLINED 본문만 확정 결과로 취급하고, 나머지는 모두 Unknown이다.
 * 로그에는 요청 ID, 결과 분류, 예외 타입만 남긴다(본문·authToken 금지).
 */
public class HttpPaymentGateway implements PaymentGateway {

    static final String REASON_COMMUNICATION = "COMMUNICATION_ERROR";
    static final String REASON_HTTP_STATUS = "UNEXPECTED_HTTP_STATUS";
    static final String REASON_EMPTY_BODY = "EMPTY_BODY";
    static final String REASON_REQUEST_ID = "REQUEST_ID_MISMATCH";
    static final String REASON_UNKNOWN_STATUS = "UNKNOWN_STATUS_VALUE";
    static final String REASON_EXT_TX_ID = "INVALID_EXT_TX_ID";
    static final String REASON_DECLINE_CODE = "INVALID_DECLINE_CODE";

    private static final int MAX_EXT_TX_ID_LENGTH = 64;
    private static final Logger log = LoggerFactory.getLogger(HttpPaymentGateway.class);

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
            ResponseEntity<GatewayResponse> entity = client.post()
                    .uri("/v1/authorizations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new GatewayRequest(
                            request.merchantRequestId(), request.amount().value(), request.authToken()))
                    .retrieve()
                    .toEntity(GatewayResponse.class);
            return logged(request, classify(request, entity));
        } catch (RestClientException e) {
            log.warn("결제사 호출 실패 requestId={} result=UNKNOWN exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            return new Unknown(REASON_COMMUNICATION);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    private GatewayResult classify(AuthorizationRequest request, ResponseEntity<GatewayResponse> entity) {
        // 3xx 등 200이 아닌 응답은 본문이 그럴듯해도 판정하지 않는다
        if (entity.getStatusCode().value() != HttpStatus.OK.value()) {
            return new Unknown(REASON_HTTP_STATUS);
        }
        GatewayResponse body = entity.getBody();
        if (body == null) {
            return new Unknown(REASON_EMPTY_BODY);
        }
        if (!request.merchantRequestId().equals(body.requestId())) {
            return new Unknown(REASON_REQUEST_ID);
        }
        if ("APPROVED".equals(body.status())) {
            String extTxId = body.extTxId();
            if (extTxId == null || extTxId.isBlank() || extTxId.length() > MAX_EXT_TX_ID_LENGTH) {
                return new Unknown(REASON_EXT_TX_ID);
            }
            return new Approved(extTxId);
        }
        if ("DECLINED".equals(body.status())) {
            if (body.declineCode() == null || body.declineCode().isBlank()) {
                return new Unknown(REASON_DECLINE_CODE);
            }
            return new Declined(body.declineCode());
        }
        return new Unknown(REASON_UNKNOWN_STATUS);
    }

    private GatewayResult logged(AuthorizationRequest request, GatewayResult result) {
        if (result instanceof Unknown unknown) {
            log.warn("결제사 응답 계약 위반 requestId={} result=UNKNOWN reason={}",
                    request.merchantRequestId(), unknown.reason());
        } else {
            log.info("결제사 응답 requestId={} result={}",
                    request.merchantRequestId(), result.getClass().getSimpleName());
        }
        return result;
    }

    /** HTTP 요청 본문. authToken 원문이 toString으로 새지 않도록 가린다. */
    record GatewayRequest(String requestId, long amount, String authToken) {

        @Override
        public String toString() {
            return "GatewayRequest[requestId=" + requestId + ", amount=" + amount + ", authToken=****]";
        }
    }

    private record GatewayResponse(String requestId, String status, String extTxId, String declineCode) {}
}

package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.GatewayResult.Approved;
import com.paymentlab.gateway.port.GatewayResult.Declined;
import com.paymentlab.gateway.port.GatewayResult.Unknown;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.InquiryResult.Failed;
import com.paymentlab.gateway.port.InquiryResult.NotFound;
import com.paymentlab.gateway.port.InquiryResult.NotFoundFinal;
import com.paymentlab.gateway.port.InquiryResult.Pending;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.shared.money.Money;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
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
 * Mock Gateway 계약을 호출하는 어댑터. 승인은 POST /v1/authorizations, 승인 조회는 GET /v1/authorizations/{requestId},
 * 취소는 POST /v1/cancellations, 취소 조회는 GET /v1/cancellations/{cancelRequestId}를 쓴다.
 * 상태 코드, Content-Type, 본문을 메시지 변환기에 맡기지 않고 직접 검증하며,
 * HTTP 200과 검증된 APPROVED/DECLINED(취소는 CANCELED/REJECTED) 본문만 확정 결과로 취급한다.
 * 나머지는 모두 사유가 붙은 Unknown이다(조회는 Failed). 취소 요청의 202·409·410 등 non-200 응답도 Unknown이다.
 * 조회에서는 검증을 통과한 NOT_FOUND·NOT_FOUND_FINAL·PENDING(취소 조회는 CONFLICT 포함)을 각각의 결과로 반환하고,
 * 검증에 실패하거나 알 수 없는 상태이면 Failed로 구분한다(미확정 유지).
 * 응답 본문은 MAX_RESPONSE_BYTES+1바이트까지만 읽고, 초과하면 파싱하지 않고 거부한다.
 * 로그에는 요청 ID, 사유, 예외 타입만 남긴다(본문·예외 메시지·authToken 금지).
 */
public class HttpPaymentGateway implements PaymentGateway {

    static final String REASON_COMMUNICATION = "COMMUNICATION_ERROR";
    static final String REASON_RESPONSE_TIMEOUT = "RESPONSE_TIMEOUT";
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
    static final String REASON_AMOUNT = "INVALID_AMOUNT";
    static final String REASON_TOO_LARGE = "RESPONSE_TOO_LARGE";

    /** 응답 본문 읽기 상한. 이보다 크면 파싱하지 않고 거부한다. */
    static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final int MAX_EXT_TX_ID_LENGTH = 64;
    private static final Logger log = LoggerFactory.getLogger(HttpPaymentGateway.class);

    /** 어댑터 전용 파서(스레드 안전). 중복 키와 후행 토큰을 거부하며 전역 ObjectMapper와 무관하다. */
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Map<String, RestClient> clientsByProvider;

    private final boolean connectFailureAsNotSent;

    /** 순환 원인 체인에서 무한 루프에 빠지지 않도록 하는 탐색 깊이 상한. */
    private static final int MAX_CAUSE_DEPTH = 20;

    public HttpPaymentGateway(Map<String, RestClient> clientsByProvider) {
        this(clientsByProvider, true);
    }

    public HttpPaymentGateway(Map<String, RestClient> clientsByProvider, boolean connectFailureAsNotSent) {
        this.clientsByProvider = Map.copyOf(clientsByProvider);
        this.connectFailureAsNotSent = connectFailureAsNotSent;
    }

    /**
     * 원인 체인에 연결 성립 전 실패가 있는지 본다. HttpConnectTimeoutException은 HttpTimeoutException의
     * 하위 타입이므로 먼저 검사하고, 그 외 HttpTimeoutException(응답 timeout 등)은 요청이 나갔을 수 있어 해당하지 않는다.
     * 순환 원인 체인에서 무한 루프에 빠지지 않도록 {@link #MAX_CAUSE_DEPTH}까지만 따라간다.
     */
    static boolean isBeforeConnection(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++, t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException) {
                return true;
            }
            if (t instanceof HttpTimeoutException) {
                return false;
            }
            if (t instanceof ConnectException || t instanceof UnknownHostException
                    || t instanceof NoRouteToHostException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 통신 실패의 사유. 원인 체인에 HttpConnectTimeoutException이 아닌 HttpTimeoutException이 있으면
     * RESPONSE_TIMEOUT, 아니면 COMMUNICATION_ERROR다. 판정(Unknown·Failed)은 사유와 무관하게 같다.
     */
    static String communicationReason(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++, t = t.getCause()) {
            if (t instanceof HttpTimeoutException && !(t instanceof HttpConnectTimeoutException)) {
                return REASON_RESPONSE_TIMEOUT;
            }
        }
        return REASON_COMMUNICATION;
    }

    @Override
    public GatewayResult authorize(AuthorizationRequest request) {
        RestClient client = clientFor(request.provider());
        // 응답 콜백에 진입했다면 연결은 이미 성립했고 요청이 나간 뒤다. 이후 본문 읽기 예외의 원인 체인에
        // 연결 예외가 섞여 있어도 NotSent로 보내지 않도록 호출별로 진입 여부를 기록한다
        AtomicBoolean responseStarted = new AtomicBoolean();
        try {
            GatewayResult result = client.post()
                    .uri("/v1/authorizations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new GatewayRequest(
                            request.merchantRequestId(), request.amount().value(), request.authToken(),
                            request.requestedAt()))
                    .exchange((req, res) -> {
                        responseStarted.set(true);
                        return classify(request, readRaw(res));
                    });
            return logged(request, result);
        } catch (RestClientException e) {
            if (connectFailureAsNotSent && !responseStarted.get() && isBeforeConnection(e)) {
                log.warn("결제사 연결 실패 requestId={} result=NOT_SENT reason={} exception={}",
                        request.merchantRequestId(), NotSentReason.CONNECT_FAILED, e.getClass().getSimpleName());
                return new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED);
            }
            String reason = communicationReason(e);
            log.warn("결제사 호출 실패 requestId={} result=UNKNOWN reason={} exception={}",
                    request.merchantRequestId(), reason, e.getClass().getSimpleName());
            return new Unknown(reason);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    @Override
    public InquiryResult inquire(InquiryRequest request) {
        RestClient client = clientFor(request.provider());
        try {
            InquiryResult result = client.get()
                    .uri("/v1/authorizations/{requestId}?requestedAt={requestedAt}",
                            request.merchantRequestId(), request.requestedAt().toString())
                    .exchange((req, res) -> classifyInquiry(request, readRaw(res)));
            return loggedInquiry(request, result);
        } catch (RestClientException e) {
            String reason = communicationReason(e);
            log.warn("결제사 조회 실패 requestId={} result=FAILED reason={} exception={}",
                    request.merchantRequestId(), reason, e.getClass().getSimpleName());
            return new Failed(reason, InquiryFailure.NO_RESPONSE);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    @Override
    public CancelResult cancel(CancellationRequest request) {
        RestClient client = clientFor(request.provider());
        try {
            CancelResult result = client.post()
                    .uri("/v1/cancellations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new CancelWireRequest(request.merchantRequestId(), request.originalExtTxId(),
                            request.amount().value(), request.requestedAt()))
                    .exchange((req, res) -> classifyCancel(request, readRaw(res)));
            if (result instanceof CancelResult.Unknown unknown) {
                log.warn("결제사 취소 응답 확정 불가 requestId={} result=UNKNOWN reason={}",
                        request.merchantRequestId(), unknown.reason());
            } else {
                log.info("결제사 취소 응답 requestId={} result={}",
                        request.merchantRequestId(), result.getClass().getSimpleName());
            }
            return result;
        } catch (RestClientException e) {
            String reason = communicationReason(e);
            log.warn("결제사 취소 호출 실패 requestId={} result=UNKNOWN reason={} exception={}",
                    request.merchantRequestId(), reason, e.getClass().getSimpleName());
            return new CancelResult.Unknown(reason);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    @Override
    public CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request) {
        RestClient client = clientFor(request.provider());
        try {
            CancellationInquiryResult result = client.get()
                    .uri("/v1/cancellations/{cancelRequestId}?requestedAt={requestedAt}&originalExtTxId={originalExtTxId}",
                            request.merchantRequestId(), request.requestedAt().toString(), request.originalExtTxId())
                    .exchange((req, res) -> classifyCancelInquiry(request, readRaw(res)));
            if (result instanceof CancellationInquiryResult.Failed failed) {
                log.warn("결제사 취소 조회 응답 확정 불가 requestId={} result=FAILED reason={}",
                        request.merchantRequestId(), failed.reason());
            } else {
                log.info("결제사 취소 조회 응답 requestId={} result={}",
                        request.merchantRequestId(), result.getClass().getSimpleName());
            }
            return result;
        } catch (RestClientException e) {
            String reason = communicationReason(e);
            log.warn("결제사 취소 조회 실패 requestId={} result=FAILED reason={} exception={}",
                    request.merchantRequestId(), reason, e.getClass().getSimpleName());
            return new CancellationInquiryResult.Failed(reason, InquiryFailure.NO_RESPONSE);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    request.merchantRequestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    private RestClient clientFor(String provider) {
        RestClient client = clientsByProvider.get(provider);
        if (client == null) {
            // 설정 오류는 장애 분류 대상이 아니라 버그이므로 전파한다
            throw new IllegalStateException("결제사 클라이언트가 설정되지 않았습니다: " + provider);
        }
        return client;
    }

    /** 응답 원문. 본문은 상한+1바이트까지만 읽으며, 상한을 넘으면 bodyBytes 대신 tooLarge만 표시한다. */
    record RawResponse(int statusCode, String contentType, byte[] bodyBytes, boolean tooLarge) {}

    static RawResponse readRaw(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res)
            throws IOException {
        InputStream body = res.getBody();
        byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
        boolean tooLarge = bytes.length > MAX_RESPONSE_BYTES;
        if (tooLarge) {
            // 콜백이 끝나면 응답 close()가 남은 본문을 drain하므로, 여기서 먼저 닫아 계속 오는 본문이나 정지한 서버를 기다리지 않게 한다
            try {
                body.close();
            } catch (IOException ignored) {
                // 이미 크기 초과로 판정했으므로 정리 단계 오류로 사유를 바꾸지 않는다
            }
        }
        return new RawResponse(res.getStatusCode().value(), res.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE),
                tooLarge ? null : bytes, tooLarge);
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

    /** 승인·조회가 함께 쓰는 검증 결과. 실패면 reason, 성공이면 문자열 필드가 채워진다. */
    record Envelope(String reason, JsonNode root, String status, String extTxId, String declineCode) {

        static Envelope failure(String reason) {
            return new Envelope(reason, null, null, null, null);
        }
    }

    /** 전송·인코딩·JSON 구조·문자열 필드 타입·requestId 일치까지 검증한다(status 해석은 호출자 몫). */
    private static Envelope parseEnvelope(String expectedRequestId, RawResponse raw) {
        return parseEnvelope("requestId", List.of("requestId", "status", "extTxId", "declineCode"),
                expectedRequestId, raw);
    }

    /** 요청 ID 필드명과 문자열이어야 하는 필드 목록만 다르고 나머지 검증은 승인·조회·취소가 공유한다. */
    static Envelope parseEnvelope(String idField, List<String> stringFields, String expectedRequestId,
            RawResponse raw) {
        // 상한 초과가 최우선이다(이미 읽은 본문 크기로 판단하며 파싱하지 않는다)
        if (raw.tooLarge()) {
            return Envelope.failure(REASON_TOO_LARGE);
        }
        // 200이 아닌 응답(3xx·4xx·5xx 포함)은 본문이 그럴듯해도 판정하지 않는다
        if (raw.statusCode() != 200) {
            return Envelope.failure(REASON_HTTP_STATUS);
        }
        if (!isJson(raw.contentType())) {
            return Envelope.failure(REASON_CONTENT_TYPE);
        }
        String body = decodeUtf8(raw.bodyBytes());
        if (body == null) {
            return Envelope.failure(REASON_ENCODING);
        }
        if (body.isBlank()) {
            return Envelope.failure(REASON_EMPTY_BODY);
        }
        JsonNode root;
        try {
            root = STRICT_JSON.readTree(body);
        } catch (JacksonException e) {
            return Envelope.failure(REASON_MALFORMED_BODY);
        }
        if (root == null || !root.isObject()) {
            return Envelope.failure(REASON_MALFORMED_BODY);
        }
        for (String field : stringFields) {
            JsonNode node = root.get(field);
            if (node != null && !node.isNull() && !node.isString()) {
                return Envelope.failure(REASON_FIELD_TYPE);
            }
        }
        if (!expectedRequestId.equals(text(root, idField))) {
            return Envelope.failure(REASON_REQUEST_ID);
        }
        return new Envelope(null, root, text(root, "status"), text(root, "extTxId"), text(root, "declineCode"));
    }

    /** APPROVED 응답을 검증한다. declineCode 충돌과 extTxId 유효성을 직접 확인하며, 위반이 없으면 null을 반환한다. */
    private static String approvedViolation(Envelope e) {
        if (e.declineCode() != null) {
            return REASON_CONFLICT;
        }
        return extTxIdViolation(e.extTxId());
    }

    /** 승인 extTxId와 취소 cancelExtTxId가 공유하는 검증. 비어 있지 않고 64자 이하여야 하며 위반이 없으면 null이다. */
    private static String extTxIdViolation(String id) {
        return id == null || id.isBlank() || id.length() > MAX_EXT_TX_ID_LENGTH ? REASON_EXT_TX_ID : null;
    }

    private static String declinedViolation(Envelope e) {
        if (e.extTxId() != null) {
            return REASON_CONFLICT;
        }
        if (e.declineCode() == null || e.declineCode().isBlank()) {
            return REASON_DECLINE_CODE;
        }
        return null;
    }

    private GatewayResult classify(AuthorizationRequest request, RawResponse raw) {
        Envelope e = parseEnvelope(request.merchantRequestId(), raw);
        if (e.reason() != null) {
            return new Unknown(e.reason());
        }
        if ("APPROVED".equals(e.status())) {
            String violation = approvedViolation(e);
            return violation != null ? new Unknown(violation) : new Approved(e.extTxId());
        }
        if ("DECLINED".equals(e.status())) {
            String violation = declinedViolation(e);
            return violation != null ? new Unknown(violation) : new Declined(e.declineCode());
        }
        return new Unknown(REASON_UNKNOWN_STATUS);
    }

    /** 5xx는 사유(크기 초과 등)와 무관하게 결제사가 답하지 못한 것으로 본다. */
    private static InquiryFailure failureKind(RawResponse raw) {
        return raw.statusCode() >= 500 && raw.statusCode() < 600
                ? InquiryFailure.NO_RESPONSE : InquiryFailure.UNTRUSTED;
    }

    private InquiryResult classifyInquiry(InquiryRequest request, RawResponse raw) {
        Envelope e = parseEnvelope(request.merchantRequestId(), raw);
        if (e.reason() != null) {
            return new Failed(e.reason(), failureKind(raw));
        }
        if (e.status() == null) {
            return new Failed(REASON_UNKNOWN_STATUS);
        }
        return switch (e.status()) {
            case "APPROVED" -> {
                String violation = approvedViolation(e);
                if (violation != null) {
                    yield new Failed(violation);
                }
                yield amountOrFailure(e.root(), amount -> new InquiryResult.Approved(e.extTxId(), amount));
            }
            case "DECLINED" -> {
                String violation = declinedViolation(e);
                if (violation != null) {
                    yield new Failed(violation);
                }
                yield amountOrFailure(e.root(), amount -> new InquiryResult.Declined(e.declineCode(), amount));
            }
            case "NOT_FOUND", "NOT_FOUND_FINAL", "PENDING" -> {
                JsonNode amount = e.root().get("amount");
                boolean hasAmount = amount != null && !amount.isNull();
                if (e.extTxId() != null || e.declineCode() != null || hasAmount) {
                    yield new Failed(REASON_CONFLICT);
                }
                yield switch (e.status()) {
                    case "NOT_FOUND" -> new NotFound();
                    case "NOT_FOUND_FINAL" -> new NotFoundFinal();
                    default -> new Pending();
                };
            }
            default -> new Failed(REASON_UNKNOWN_STATUS);
        };
    }

    private static final List<String> CANCEL_STRING_FIELDS =
            List.of("cancelRequestId", "status", "cancelExtTxId", "rejectCode");

    /** 취소·취소 조회 응답의 검증 결과. 실패면 reason, 확정 상태면 필드가 채워지고 비확정 상태면 둘 다 null이다. */
    private record CancelBody(String reason, String status, String cancelExtTxId, String rejectCode, Money amount) {

        static CancelBody failure(String reason) {
            return new CancelBody(reason, null, null, null, null);
        }
    }

    /**
     * 취소 응답 공통 검증. CANCELED는 cancelExtTxId·amount, REJECTED는 rejectCode·amount가 필수이며 반대 근거 필드가 있으면 충돌이다.
     * 비확정 상태(allowedNonFinal)는 근거 필드가 하나라도 null이 아니면 충돌이다(2a 조회와 같은 규칙).
     */
    private static CancelBody parseCancelBody(String expectedRequestId, RawResponse raw, List<String> allowedNonFinal) {
        Envelope e = parseEnvelope("cancelRequestId", CANCEL_STRING_FIELDS, expectedRequestId, raw);
        if (e.reason() != null) {
            return CancelBody.failure(e.reason());
        }
        String cancelExtTxId = text(e.root(), "cancelExtTxId");
        String rejectCode = text(e.root(), "rejectCode");
        JsonNode amountNode = e.root().get("amount");
        boolean hasAmount = amountNode != null && !amountNode.isNull();
        if ("CANCELED".equals(e.status())) {
            if (rejectCode != null) {
                return CancelBody.failure(REASON_CONFLICT);
            }
            String idViolation = extTxIdViolation(cancelExtTxId);
            if (idViolation != null) {
                return CancelBody.failure(idViolation);
            }
        } else if ("REJECTED".equals(e.status())) {
            if (cancelExtTxId != null) {
                return CancelBody.failure(REASON_CONFLICT);
            }
            if (rejectCode == null || rejectCode.isBlank()) {
                return CancelBody.failure(REASON_DECLINE_CODE);
            }
        } else if (e.status() != null && allowedNonFinal.contains(e.status())) {
            if (cancelExtTxId != null || rejectCode != null || hasAmount) {
                return CancelBody.failure(REASON_CONFLICT);
            }
            return new CancelBody(null, e.status(), null, null, null);
        } else {
            return CancelBody.failure(REASON_UNKNOWN_STATUS);
        }
        String amountViolation = amountViolation(amountNode);
        if (amountViolation != null) {
            return CancelBody.failure(amountViolation);
        }
        return new CancelBody(null, e.status(), cancelExtTxId, rejectCode, Money.won(amountNode.longValue()));
    }

    private CancelResult classifyCancel(CancellationRequest request, RawResponse raw) {
        // 취소 응답은 확정 상태(CANCELED·REJECTED)만 허용한다. 202 PENDING 등은 200이 아니므로 이미 걸러진다
        CancelBody b = parseCancelBody(request.merchantRequestId(), raw, List.of());
        if (b.reason() != null) {
            return new CancelResult.Unknown(b.reason());
        }
        return switch (b.status()) {
            case "CANCELED" -> new CancelResult.Canceled(b.cancelExtTxId(), b.amount());
            case "REJECTED" -> new CancelResult.Rejected(b.rejectCode(), b.amount());
            default -> new CancelResult.Unknown(REASON_UNKNOWN_STATUS);
        };
    }

    private CancellationInquiryResult classifyCancelInquiry(CancellationInquiryRequest request, RawResponse raw) {
        CancelBody b = parseCancelBody(request.merchantRequestId(), raw,
                List.of("NOT_FOUND", "NOT_FOUND_FINAL", "PENDING", "CONFLICT"));
        if (b.reason() != null) {
            return new CancellationInquiryResult.Failed(b.reason(), failureKind(raw));
        }
        return switch (b.status()) {
            case "CANCELED" -> new CancellationInquiryResult.Canceled(b.cancelExtTxId(), b.amount());
            case "REJECTED" -> new CancellationInquiryResult.Rejected(b.rejectCode(), b.amount());
            case "NOT_FOUND" -> new CancellationInquiryResult.NotFound();
            case "NOT_FOUND_FINAL" -> new CancellationInquiryResult.NotFoundFinal();
            case "PENDING" -> new CancellationInquiryResult.Pending();
            case "CONFLICT" -> new CancellationInquiryResult.Conflict();
            default -> new CancellationInquiryResult.Failed(REASON_UNKNOWN_STATUS);
        };
    }

    /** amount는 양의 JSON 정수(long 범위)만 허용한다. 누락·null은 INVALID_AMOUNT, 숫자가 아니면 INVALID_FIELD_TYPE. */
    private static InquiryResult amountOrFailure(JsonNode root, Function<Money, InquiryResult> onValid) {
        JsonNode node = root.get("amount");
        String violation = amountViolation(node);
        if (violation != null) {
            return new Failed(violation);
        }
        return onValid.apply(Money.won(node.longValue()));
    }

    /** 조회·취소 응답이 공유하는 amount 검증. 위반 사유를 반환하며 유효하면 null이다. */
    private static String amountViolation(JsonNode node) {
        if (node == null || node.isNull()) {
            return REASON_AMOUNT;
        }
        if (!node.isNumber()) {
            return REASON_FIELD_TYPE;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) {
            return REASON_AMOUNT;
        }
        return null;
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

    /**
     * 오류 응답 본문의 문자열 code. 크기 상한 안의 JSON 객체가 아니거나 code가 문자열이 아니면 null이다.
     * HTTP 상태는 보지 않으므로 호출자가 확인한다.
     */
    static String errorCode(RawResponse raw) {
        if (raw.tooLarge() || !isJson(raw.contentType())) {
            return null;
        }
        String body = decodeUtf8(raw.bodyBytes());
        if (body == null) {
            return null;
        }
        try {
            JsonNode root = STRICT_JSON.readTree(body);
            JsonNode code = root == null || !root.isObject() ? null : root.get("code");
            return code != null && code.isString() ? code.asString() : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    static String text(JsonNode root, String field) {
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

    private InquiryResult loggedInquiry(InquiryRequest request, InquiryResult result) {
        if (result instanceof Failed failed) {
            log.warn("결제사 조회 응답 확정 불가 requestId={} result=FAILED reason={}",
                    request.merchantRequestId(), failed.reason());
        } else {
            log.info("결제사 조회 응답 requestId={} result={}",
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

    /** 취소 HTTP 요청 본문. */
    record CancelWireRequest(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt) {}
}

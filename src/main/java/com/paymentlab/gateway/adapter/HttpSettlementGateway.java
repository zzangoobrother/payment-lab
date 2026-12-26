package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Mock 결제사의 매입 청구 접수(POST /v1/acquisitions)와 파일 내보내기(GET /v1/settlement-files/{type}) 어댑터.
 * 본문 검증·크기 상한·로그 규칙은 {@link HttpPaymentGateway}와 같다. HTTP 200과 검증된 ACCEPTED/REJECTED 본문,
 * 그리고 요청 ID 충돌(409, code=REQUEST_ID_CONFLICT)만 확정 결과이고 나머지는 모두 Unknown이다.
 * 로그에는 요청 ID, 사유, 예외 타입만 남긴다.
 */
public class HttpSettlementGateway implements SettlementGateway {

    static final String REASON_REJECT_CODE = "INVALID_REJECT_CODE";
    static final String REASON_ACQUISITION_DATE = "INVALID_ACQUISITION_DATE";

    /** 같은 요청 ID가 다른 내용으로 이미 접수돼 있다. 앱은 청구 내용을 바꾸지 않으므로 다시 보내도 접수될 수 없다. */
    private static final String REQUEST_ID_CONFLICT = "REQUEST_ID_CONFLICT";
    private static final int MAX_REJECT_CODE_LENGTH = 64;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final MediaType TEXT_CSV = new MediaType("text", "csv");
    private static final List<String> STRING_FIELDS =
            List.of("requestId", "status", "rejectCode", "acquisitionDate");
    private static final Logger log = LoggerFactory.getLogger(HttpSettlementGateway.class);

    private final Map<String, RestClient> clientsByProvider;

    public HttpSettlementGateway(Map<String, RestClient> clientsByProvider) {
        this.clientsByProvider = Map.copyOf(clientsByProvider);
    }

    @Override
    public AcquisitionSubmitResult submit(AcquisitionSubmission submission) {
        RestClient client = clientFor(submission.provider());
        try {
            AcquisitionSubmitResult result = client.post()
                    .uri("/v1/acquisitions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new AcquisitionWireRequest(submission.requestId(), submission.kind(),
                            submission.originalExtTxId(), submission.cancelExtTxId(), submission.amount(),
                            submission.merchantId(), submission.businessDate().toString()))
                    .exchange((req, res) -> classify(submission.requestId(), HttpPaymentGateway.readRaw(res)));
            if (result instanceof AcquisitionSubmitResult.Unknown unknown) {
                log.warn("매입 청구 응답 확정 불가 requestId={} result=UNKNOWN reason={}",
                        submission.requestId(), unknown.reason());
            } else {
                log.info("매입 청구 응답 requestId={} result={}",
                        submission.requestId(), result.getClass().getSimpleName());
            }
            return result;
        } catch (RestClientException e) {
            String reason = HttpPaymentGateway.communicationReason(e);
            log.warn("매입 청구 호출 실패 requestId={} result=UNKNOWN reason={} exception={}",
                    submission.requestId(), reason, e.getClass().getSimpleName());
            return new AcquisitionSubmitResult.Unknown(reason, true);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 requestId={} exception={}",
                    submission.requestId(), e.getClass().getSimpleName());
            throw e;
        }
    }

    @Override
    public SettlementFileResult download(String provider, String fileType, LocalDate businessDate, long maxBytes) {
        RestClient client = clientFor(provider);
        try {
            SettlementFileResult result = client.get()
                    .uri("/v1/settlement-files/{type}?businessDate={date}", fileType, businessDate.toString())
                    .exchange((req, res) -> readFile(res, maxBytes));
            if (result instanceof SettlementFileResult.Downloaded) {
                log.info("원천 파일 내려받기 provider={} type={} businessDate={} result=Downloaded",
                        provider, fileType, businessDate);
            } else {
                log.warn("원천 파일 내려받기 실패 provider={} type={} businessDate={} result={}",
                        provider, fileType, businessDate, result instanceof SettlementFileResult.Unavailable u
                                ? u.reason() : result.getClass().getSimpleName());
            }
            return result;
        } catch (RestClientException e) {
            String reason = HttpPaymentGateway.communicationReason(e);
            log.warn("원천 파일 내려받기 실패 provider={} type={} businessDate={} reason={} exception={}",
                    provider, fileType, businessDate, reason,
                    e.getClass().getSimpleName());
            return new SettlementFileResult.Unavailable(reason);
        } catch (RuntimeException e) {
            log.error("결제사 어댑터 내부 오류 provider={} exception={}", provider, e.getClass().getSimpleName());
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

    private static AcquisitionSubmitResult classify(String requestId, HttpPaymentGateway.RawResponse raw) {
        if (raw.statusCode() == 409 && REQUEST_ID_CONFLICT.equals(HttpPaymentGateway.errorCode(raw))) {
            return new AcquisitionSubmitResult.Rejected(REQUEST_ID_CONFLICT);
        }
        HttpPaymentGateway.Envelope e =
                HttpPaymentGateway.parseEnvelope("requestId", STRING_FIELDS, requestId, raw);
        if (e.reason() != null) {
            return new AcquisitionSubmitResult.Unknown(e.reason());
        }
        String rejectCode = HttpPaymentGateway.text(e.root(), "rejectCode");
        String acquisitionDate = HttpPaymentGateway.text(e.root(), "acquisitionDate");
        if ("ACCEPTED".equals(e.status())) {
            if (rejectCode != null) {
                return new AcquisitionSubmitResult.Unknown(HttpPaymentGateway.REASON_CONFLICT);
            }
            LocalDate date = date(acquisitionDate);
            return date == null ? new AcquisitionSubmitResult.Unknown(REASON_ACQUISITION_DATE)
                    : new AcquisitionSubmitResult.Accepted(date);
        }
        if ("REJECTED".equals(e.status())) {
            if (acquisitionDate != null) {
                return new AcquisitionSubmitResult.Unknown(HttpPaymentGateway.REASON_CONFLICT);
            }
            if (rejectCode == null || rejectCode.isBlank() || rejectCode.length() > MAX_REJECT_CODE_LENGTH) {
                return new AcquisitionSubmitResult.Unknown(REASON_REJECT_CODE);
            }
            return new AcquisitionSubmitResult.Rejected(rejectCode);
        }
        return new AcquisitionSubmitResult.Unknown(HttpPaymentGateway.REASON_UNKNOWN_STATUS);
    }

    /** YYYY-MM-DD가 아니면 null이다. */
    private static LocalDate date(String value) {
        // 형식을 먼저 본다. LocalDate.parse는 +10000-01-01 같은 확장 연도와 음수 연도도 받는다
        if (value == null || !DATE.matcher(value).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 200이고 text/csv일 때만 본문을 상한+1바이트까지 읽는다. */
    private static SettlementFileResult readFile(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res,
            long maxBytes) throws IOException {
        InputStream body = res.getBody();
        SettlementFileResult result;
        if (res.getStatusCode().value() != 200) {
            result = new SettlementFileResult.Unavailable(HttpPaymentGateway.REASON_HTTP_STATUS);
        } else if (!isCsv(res.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE))) {
            result = new SettlementFileResult.Unavailable(HttpPaymentGateway.REASON_CONTENT_TYPE);
        } else {
            // 배열 길이 한계를 넘는 상한은 그 한계로 낮춘다
            int limit = (int) Math.min(maxBytes, Integer.MAX_VALUE - 16);
            byte[] bytes = body.readNBytes(limit + 1);
            if (bytes.length <= limit) {
                return new SettlementFileResult.Downloaded(bytes);
            }
            result = new SettlementFileResult.TooLarge();
        }
        // 응답 close()가 남은 본문을 drain하므로 먼저 닫아, 계속 오는 본문을 기다리지 않는다
        try {
            body.close();
        } catch (IOException ignored) {
            // 이미 판정했으므로 정리 단계 오류로 사유를 바꾸지 않는다
        }
        return result;
    }

    private static boolean isCsv(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        try {
            return TEXT_CSV.equalsTypeAndSubtype(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    /** HTTP 요청 본문. */
    record AcquisitionWireRequest(String requestId, String kind, String originalExtTxId, String cancelExtTxId,
            long amount, String merchantId, String businessDate) {
    }
}

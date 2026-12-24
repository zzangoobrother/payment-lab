package com.mockpg;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 매입 청구 접수 API. 판정은 저장소가 하고, 응답 지연 장애만 커밋 뒤 여기서 적용한다. */
@RestController
@RequestMapping("/v1/acquisitions")
public class AcquisitionController {

    /** 취소 API와 같은 이유로 본문을 엄격하게 읽는다(금액의 소수·문자열, 중복 키 거부). */
    private static final JsonMapper STRICT_MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final int MERCHANT_ID_MAX_LENGTH = 32;

    private final AcquisitionStore store;

    public AcquisitionController(AcquisitionStore store) {
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<?> accept(@RequestBody String body) throws InterruptedException {
        AcquisitionStore.Claim claim = parse(body);
        if (claim == null) {
            return ResponseEntity.badRequest().build();
        }
        AcquisitionStore.Accepted accepted = store.accept(claim);
        // 접수를 커밋한 뒤 지연시켜, 청구 후 응답 유실 상황을 재현한다
        if (accepted.delayMillis() > 0) {
            Thread.sleep(accepted.delayMillis());
        }
        return ResponseEntity.ok(accepted.view());
    }

    /** 형식이 맞지 않으면 null이다. */
    private static AcquisitionStore.Claim parse(String body) {
        JsonNode root;
        try {
            root = STRICT_MAPPER.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        String requestId = text(root, "requestId");
        String kind = text(root, "kind");
        String originalExtTxId = text(root, "originalExtTxId");
        String merchantId = text(root, "merchantId");
        LocalDate businessDate = date(text(root, "businessDate"));
        JsonNode amount = root.get("amount");
        if (!valid(requestId, AuthorizationStore.REQUEST_ID_MAX_LENGTH)
                || !valid(originalExtTxId, AuthorizationStore.REQUEST_ID_MAX_LENGTH)
                || !valid(merchantId, MERCHANT_ID_MAX_LENGTH)
                || businessDate == null
                || amount == null || !amount.isIntegralNumber() || !amount.canConvertToLong()
                || amount.longValue() <= 0) {
            return null;
        }
        // cancelExtTxId는 REFUND에만 있어야 한다. 명시적 null은 없는 것으로 본다
        String cancelExtTxId = text(root, "cancelExtTxId");
        boolean cancelAbsent = root.get("cancelExtTxId") == null || root.get("cancelExtTxId").isNull();
        boolean kindValid = AcquisitionStore.PURCHASE.equals(kind) && cancelAbsent
                || AcquisitionStore.REFUND.equals(kind)
                        && valid(cancelExtTxId, AuthorizationStore.REQUEST_ID_MAX_LENGTH);
        if (!kindValid) {
            return null;
        }
        return new AcquisitionStore.Claim(requestId, kind, originalExtTxId, cancelExtTxId, amount.longValue(),
                merchantId, businessDate);
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isString() ? node.stringValue() : null;
    }

    private static boolean valid(String value, int maxLength) {
        return value != null && !value.isBlank() && value.length() <= maxLength;
    }

    private static LocalDate date(String value) {
        if (value == null || !DATE.matcher(value).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException e) {
            return null;
        }
    }

    @ExceptionHandler(AcquisitionStore.RequestIdConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "REQUEST_ID_CONFLICT"));
    }
}

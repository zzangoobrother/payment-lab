package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionRequest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 새 매입 청구를 여러 행 INSERT로 넣는다(5c 설계 5.8). ID는 받은 순서대로 늘어난다. 넣는 것은 보낸 적 없는
 * 청구뿐이라 거절 코드와 전송 시각은 null이고 전송 횟수와 버전은 0이다. 청구 생성은 결제사 하나가 통째로 커밋돼야
 * 하므로 호출자의 트랜잭션 안에서만 부른다.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class AcquisitionRequestWriter {

    private static final List<String> COLUMNS = List.of("request_id", "payment_entry_id", "kind", "provider",
            "merchant_id", "amount", "status", "reject_code", "business_date", "submit_count", "submitted_at",
            "version", "created_at", "updated_at");

    private final JdbcTemplate jdbcTemplate;

    public AcquisitionRequestWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** @param requests {@link AcquisitionRequest#create}로 만들고 아직 저장하지 않은 청구 */
    public void insertAll(List<AcquisitionRequest> requests) {
        SqlBatches.insert(jdbcTemplate, "acquisition_request", COLUMNS, requests.stream()
                .map(request -> new Object[] {request.requestId(), request.paymentEntryId(), request.kind().name(),
                        request.provider(), request.merchantId(), request.amount().value(), request.status().name(),
                        null, request.businessDate(), 0, null, 0L, utc(request.createdAt()),
                        utc(request.updatedAt())})
                .toList());
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

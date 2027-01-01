package com.paymentlab.shared.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 멱등성 키로 처리된 요청의 기록. (clientScope, operation, idemKey)는 DB에서 유일하다. */
@Entity
@Table(name = "idempotency_request", uniqueConstraints = @UniqueConstraint(
        name = "uk_idempotency_scope_operation_key", columnNames = {"client_scope", "operation", "idem_key"}))
public class IdempotencyRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "client_scope", nullable = false, length = 32)
    private String clientScope;

    @Column(nullable = false, length = 32)
    private String operation;

    @Column(name = "idem_key", nullable = false, length = 100)
    private String idemKey;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    @Column(name = "payment_id", nullable = false)
    private long paymentId;

    /** 이 키로 시작한 취소 건. 결제 요청과 취소 건이 없던 때의 취소는 null이다. */
    @Column(name = "payment_cancel_id")
    private Long paymentCancelId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected IdempotencyRequest() {
    }

    private IdempotencyRequest(String clientScope, String operation, String idemKey, String payloadHash,
            long paymentId, Instant now) {
        this.clientScope = clientScope;
        this.operation = operation;
        this.idemKey = idemKey;
        this.payloadHash = payloadHash;
        this.paymentId = paymentId;
        this.createdAt = now;
    }

    public static IdempotencyRequest of(String clientScope, String operation, String idemKey,
            String payloadHash, long paymentId, Instant now) {
        return new IdempotencyRequest(clientScope, operation, idemKey, payloadHash, paymentId, now);
    }

    /** 취소 요청의 키. 만들거나 관찰한 취소 건을 가리키며, 가리킬 건이 없으면 null이다. */
    public static IdempotencyRequest of(String clientScope, String operation, String idemKey,
            String payloadHash, long paymentId, Long paymentCancelId, Instant now) {
        IdempotencyRequest request = of(clientScope, operation, idemKey, payloadHash, paymentId, now);
        request.paymentCancelId = paymentCancelId;
        return request;
    }

    public String payloadHash() {
        return payloadHash;
    }

    public long paymentId() {
        return paymentId;
    }

    public Long paymentCancelId() {
        return paymentCancelId;
    }
}

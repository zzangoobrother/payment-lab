-- Phase 6c: 주문 등록 식별자와 결제 이벤트 Outbox (설계 5.4)
-- 식별자 문자열 컬럼은 대소문자를 구분한다.
-- 적용하기 전에 이전 버전 앱을 모두 내린다. 이전 버전이 함께 돌면 이벤트 없이 결제를 확정한다.

-- 기존 주문과 결제는 NULL로 둔다. 주문 서비스가 등록한 주문의 결제에만 이벤트를 남긴다
ALTER TABLE orders
    ADD COLUMN registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT uk_orders_registration UNIQUE (registration_id);
ALTER TABLE payment
    ADD COLUMN order_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL;

CREATE TABLE outbox_event (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    event_id        CHAR(36)    CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payment_id      BIGINT      NOT NULL,
    sequence        INT         NOT NULL,
    event_type      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    cancel_id       BIGINT      NULL,
    payload         MEDIUMTEXT  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    state           VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    attempt_count   INT         NOT NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    lease_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    lease_until     DATETIME(6) NULL,
    last_result     VARCHAR(32) NULL,
    created_at      DATETIME(6) NOT NULL,
    sent_at         DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_outbox_event_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    CONSTRAINT fk_outbox_event_cancel FOREIGN KEY (cancel_id) REFERENCES payment_cancel (id),
    CONSTRAINT uk_outbox_event_id UNIQUE (event_id),
    CONSTRAINT uk_outbox_event_sequence UNIQUE (payment_id, sequence),
    CONSTRAINT uk_outbox_event_cancel UNIQUE (cancel_id),
    CONSTRAINT chk_outbox_event_type CHECK (event_type IN ('PAYMENT_PAID', 'PAYMENT_CANCELED')),
    CONSTRAINT chk_outbox_event_sequence CHECK (sequence >= 1 AND (sequence = 1) = (event_type = 'PAYMENT_PAID')),
    CONSTRAINT chk_outbox_event_cancel CHECK ((event_type = 'PAYMENT_CANCELED') = (cancel_id IS NOT NULL)),
    CONSTRAINT chk_outbox_event_state CHECK (state IN ('PENDING', 'SENT', 'PARKED')),
    CONSTRAINT chk_outbox_event_sent_at CHECK ((state = 'SENT') = (sent_at IS NOT NULL)),
    INDEX idx_outbox_event_due (state, next_attempt_at, id)
);

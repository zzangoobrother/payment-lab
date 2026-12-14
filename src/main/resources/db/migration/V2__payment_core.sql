-- Phase 1 결제 코어 스키마 (제안서 p.5)
-- 식별자 컬럼은 대소문자·악센트를 구분하도록 utf8mb4_0900_bin 정렬 규칙(collation)을 명시한다.

CREATE TABLE orders (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    order_ref         VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    channel           VARCHAR(16)  NOT NULL,
    member_id         BIGINT       NOT NULL,
    amount            BIGINT       NOT NULL,
    active_payment_id BIGINT       NULL,
    created_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_orders_channel_order_ref UNIQUE (channel, order_ref),
    CONSTRAINT chk_orders_amount CHECK (amount > 0)
);

CREATE TABLE payment (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    order_ref  VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    channel    VARCHAR(16)  NOT NULL,
    member_id  BIGINT       NOT NULL,
    amount     BIGINT       NOT NULL,
    currency   CHAR(3)      NOT NULL,
    status     VARCHAR(16)  NOT NULL,
    version    BIGINT       NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    updated_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_payment_channel_order_ref (channel, order_ref),
    INDEX idx_payment_status_updated_at (status, updated_at),
    CONSTRAINT chk_payment_amount CHECK (amount > 0)
);

CREATE TABLE payment_leg (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    payment_id        BIGINT      NOT NULL,
    method            VARCHAR(16) NOT NULL,
    amount            BIGINT      NOT NULL,
    status            VARCHAR(16) NOT NULL,
    active_attempt_id BIGINT      NULL,
    version           BIGINT      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_leg_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    CONSTRAINT uk_payment_leg_payment_method UNIQUE (payment_id, method),
    CONSTRAINT chk_payment_leg_amount CHECK (amount > 0)
);

CREATE TABLE payment_attempt (
    id                  BIGINT       NOT NULL AUTO_INCREMENT,
    leg_id              BIGINT       NOT NULL,
    operation           VARCHAR(16)  NOT NULL,
    attempt_no          INT          NOT NULL,
    provider            VARCHAR(16)  NOT NULL,
    merchant_request_id VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    ext_tx_id           VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    amount              BIGINT       NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    lease_until         DATETIME(6)  NULL,
    next_check_at       DATETIME(6)  NULL,
    version             BIGINT       NOT NULL,
    created_at          DATETIME(6)  NOT NULL,
    updated_at          DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_attempt_leg FOREIGN KEY (leg_id) REFERENCES payment_leg (id),
    CONSTRAINT uk_payment_attempt_leg_operation_no UNIQUE (leg_id, operation, attempt_no),
    CONSTRAINT uk_payment_attempt_provider_request UNIQUE (provider, merchant_request_id),
    INDEX idx_payment_attempt_status_next_check_at (status, next_check_at),
    CONSTRAINT chk_payment_attempt_amount CHECK (amount > 0),
    -- 다음 조회 시각 없는 UNKNOWN은 복구 조회에서 영구히 빠지므로 DB에서도 막는다
    CONSTRAINT chk_payment_attempt_unknown_next_check CHECK (status <> 'UNKNOWN' OR next_check_at IS NOT NULL)
);

CREATE TABLE payment_entry (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    leg_id     BIGINT       NOT NULL,
    attempt_id BIGINT       NULL,
    action     VARCHAR(16)  NOT NULL,
    amount     BIGINT       NOT NULL,
    source_ref VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_entry_leg FOREIGN KEY (leg_id) REFERENCES payment_leg (id),
    CONSTRAINT fk_payment_entry_attempt FOREIGN KEY (attempt_id) REFERENCES payment_attempt (id),
    CONSTRAINT uk_payment_entry_source_ref UNIQUE (source_ref),
    INDEX idx_payment_entry_leg_created_at (leg_id, created_at),
    CONSTRAINT chk_payment_entry_amount CHECK (amount > 0)
);

CREATE TABLE idempotency_request (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    client_scope VARCHAR(32)  NOT NULL,
    operation    VARCHAR(32)  NOT NULL,
    idem_key     VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payload_hash CHAR(64)     NOT NULL,
    payment_id   BIGINT       NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_idempotency_scope_operation_key UNIQUE (client_scope, operation, idem_key)
);

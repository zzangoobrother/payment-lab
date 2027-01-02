-- 주문 서비스의 스키마(설계 5.3). 식별자 문자열은 결제와 같이 utf8mb4_0900_bin이다. 시각은 UTC다.
CREATE TABLE orders (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    channel         VARCHAR(8)   CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    order_ref       VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    registration_id VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    member_id       BIGINT       NOT NULL,
    amount          BIGINT       NOT NULL,
    coupon_discount BIGINT       NOT NULL,
    status          VARCHAR(24)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payment_id      BIGINT       NULL,
    canceled_amount BIGINT       NOT NULL DEFAULT 0,
    last_sequence   BIGINT       NOT NULL DEFAULT 0,
    registered_at   DATETIME(6)  NULL,
    created_at      DATETIME(6)  NOT NULL,
    updated_at      DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_orders_channel_ref UNIQUE (channel, order_ref),
    CONSTRAINT uk_orders_registration UNIQUE (registration_id),
    CONSTRAINT uk_orders_payment UNIQUE (payment_id),
    CONSTRAINT chk_orders_amount CHECK (amount > 0),
    CONSTRAINT chk_orders_coupon_discount CHECK (coupon_discount >= 0),
    CONSTRAINT chk_orders_canceled_amount CHECK (canceled_amount >= 0 AND canceled_amount <= amount),
    CONSTRAINT chk_orders_status CHECK (
        (status = 'PAYMENT_PENDING' AND payment_id IS NULL AND canceled_amount = 0 AND last_sequence = 0)
        OR (status = 'PAID' AND payment_id IS NOT NULL AND canceled_amount = 0)
        OR (status = 'PARTIALLY_CANCELED' AND payment_id IS NOT NULL
            AND canceled_amount > 0 AND canceled_amount < amount)
        OR (status = 'CANCELED' AND payment_id IS NOT NULL AND canceled_amount = amount))
) ENGINE = InnoDB;

CREATE TABLE order_item (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    order_id         BIGINT      NOT NULL,
    item_ref         VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    list_amount      BIGINT      NOT NULL,
    product_discount BIGINT      NOT NULL,
    canceled_at      DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_order_item_ref UNIQUE (order_id, item_ref),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES orders (id)
) ENGINE = InnoDB;

-- 결제 이벤트의 수신 기록. 같은 이벤트를 두 번 반영하지 않는다
CREATE TABLE inbox_event (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    consumer    VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    event_id    VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    order_id    BIGINT      NOT NULL,
    sequence    BIGINT      NOT NULL,
    body_sha256 CHAR(64)    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    received_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_inbox_event_id UNIQUE (consumer, event_id),
    CONSTRAINT uk_inbox_event_sequence UNIQUE (consumer, order_id, sequence),
    CONSTRAINT fk_inbox_event_order FOREIGN KEY (order_id) REFERENCES orders (id)
) ENGINE = InnoDB;

-- Phase 6b: 금액 확정본과 부분 취소 (설계 5.1)
-- 식별자 문자열 컬럼은 기존처럼 utf8mb4_0900_bin을 명시한다.
-- 적용하기 전에 이전 버전 앱을 모두 내린다.

-- 진행 중인 고객 취소(CANCELING)에는 취소 건이 없어 새 코드가 이어받을 수 없다. 남아 있으면 여기서 실패해 아무것도 바뀌지 않는다.
-- 확인만 하는 임시 제약이므로 바로 지운다. 이전 버전에서 확정된 뒤 올린다.
ALTER TABLE payment ADD CONSTRAINT chk_payment_v15_no_canceling CHECK (status <> 'CANCELING');
ALTER TABLE payment DROP CHECK chk_payment_v15_no_canceling;

CREATE TABLE order_item (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    order_id         BIGINT      NOT NULL,
    item_ref         VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    list_amount      BIGINT      NOT NULL,
    product_discount BIGINT      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT uk_order_item_ref UNIQUE (order_id, item_ref),
    CONSTRAINT chk_order_item_list_amount CHECK (list_amount > 0),
    CONSTRAINT chk_order_item_product_discount CHECK (product_discount >= 0 AND product_discount <= list_amount)
);

ALTER TABLE orders
    ADD COLUMN coupon_discount BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_orders_coupon_discount CHECK (coupon_discount >= 0);

CREATE TABLE payment_quote (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    payment_id      BIGINT      NOT NULL,
    coupon_discount BIGINT      NOT NULL,
    created_at      DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_quote_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    CONSTRAINT uk_payment_quote_payment UNIQUE (payment_id)
);

CREATE TABLE payment_quote_line (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    quote_id         BIGINT      NOT NULL,
    item_ref         VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    list_amount      BIGINT      NOT NULL,
    product_discount BIGINT      NOT NULL,
    coupon_discount  BIGINT      NOT NULL,
    point_amount     BIGINT      NOT NULL,
    card_amount      BIGINT      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_quote_line_quote FOREIGN KEY (quote_id) REFERENCES payment_quote (id),
    CONSTRAINT uk_payment_quote_line_ref UNIQUE (quote_id, item_ref),
    CONSTRAINT chk_payment_quote_line_amounts CHECK (list_amount >= 0 AND product_discount >= 0
        AND coupon_discount >= 0 AND point_amount >= 0 AND card_amount >= 0
        AND list_amount = product_discount + coupon_discount + point_amount + card_amount)
);

-- open_payment_id는 진행 중일 때만 채워지므로 결제당 진행 중인 취소는 하나다
CREATE TABLE payment_cancel (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    payment_id      BIGINT      NOT NULL,
    card_amount     BIGINT      NOT NULL,
    point_amount    BIGINT      NOT NULL,
    status          VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    attempt_id      BIGINT      NULL,
    created_at      DATETIME(6) NOT NULL,
    completed_at    DATETIME(6) NULL,
    open_payment_id BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'IN_PROGRESS' THEN payment_id END) STORED,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_cancel_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    CONSTRAINT fk_payment_cancel_attempt FOREIGN KEY (attempt_id) REFERENCES payment_attempt (id),
    CONSTRAINT uk_payment_cancel_open UNIQUE (open_payment_id),
    CONSTRAINT uk_payment_cancel_attempt UNIQUE (attempt_id),
    CONSTRAINT chk_payment_cancel_amounts CHECK (card_amount >= 0 AND point_amount >= 0
        AND card_amount + point_amount > 0),
    CONSTRAINT chk_payment_cancel_status CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'REJECTED', 'NOT_PROCESSED')),
    CONSTRAINT chk_payment_cancel_completed_at CHECK ((status = 'IN_PROGRESS') = (completed_at IS NULL))
);

-- completed_line_id는 완료할 때 quote_line_id로 채운다. 유일 제약이 같은 품목의 완료 표시가 둘이 되는 것을 막는다
CREATE TABLE payment_cancel_item (
    id                BIGINT NOT NULL AUTO_INCREMENT,
    cancel_id         BIGINT NOT NULL,
    quote_line_id     BIGINT NOT NULL,
    completed_line_id BIGINT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_payment_cancel_item_cancel FOREIGN KEY (cancel_id) REFERENCES payment_cancel (id),
    CONSTRAINT fk_payment_cancel_item_line FOREIGN KEY (quote_line_id) REFERENCES payment_quote_line (id),
    CONSTRAINT uk_payment_cancel_item_line UNIQUE (cancel_id, quote_line_id),
    CONSTRAINT uk_payment_cancel_item_completed UNIQUE (completed_line_id),
    CONSTRAINT chk_payment_cancel_item_completed CHECK (completed_line_id IS NULL OR completed_line_id = quote_line_id)
);

ALTER TABLE payment_leg
    ADD COLUMN canceled_amount BIGINT NOT NULL DEFAULT 0;

-- 끝난 취소(고객 취소, 보상 취소)는 전액 취소였다. 취소 건은 만들지 않는다
UPDATE payment_leg SET canceled_amount = amount WHERE status = 'CANCELED';

ALTER TABLE payment_leg
    ADD CONSTRAINT chk_payment_leg_canceled_amount CHECK (canceled_amount >= 0 AND canceled_amount <= amount);

-- 새 유일 제약을 먼저 만들고 옛것을 지운다(leg_id FK가 쓸 인덱스가 끊기지 않게).
-- 취소 건이 없는 원장(승인, 보상 취소, 옛 취소)은 cancel_key가 0이라 지금처럼 Leg·action당 하나다
ALTER TABLE payment_entry
    ADD COLUMN cancel_id  BIGINT NULL,
    ADD COLUMN cancel_key BIGINT GENERATED ALWAYS AS (IFNULL(cancel_id, 0)) STORED,
    ADD CONSTRAINT fk_payment_entry_cancel FOREIGN KEY (cancel_id) REFERENCES payment_cancel (id),
    ADD CONSTRAINT chk_payment_entry_authorize_cancel CHECK (action <> 'AUTHORIZE' OR cancel_id IS NULL),
    ADD CONSTRAINT uk_payment_entry_leg_action_cancel UNIQUE (leg_id, action, cancel_key);

ALTER TABLE payment_entry
    DROP INDEX uk_payment_entry_leg_action;

ALTER TABLE idempotency_request
    ADD COLUMN payment_cancel_id BIGINT NULL,
    ADD CONSTRAINT fk_idempotency_request_cancel FOREIGN KEY (payment_cancel_id) REFERENCES payment_cancel (id);

ALTER TABLE point_reservation_lot
    ADD COLUMN restored_amount BIGINT NOT NULL DEFAULT 0;

-- 끝난 복원(RESTORED)은 적립분 전액 복원이었다
UPDATE point_reservation_lot l
    JOIN point_reservation r ON r.id = l.reservation_id
SET l.restored_amount = l.amount
WHERE r.status = 'RESTORED';

ALTER TABLE point_reservation_lot
    ADD CONSTRAINT chk_point_reservation_lot_restored CHECK (restored_amount >= 0 AND restored_amount <= amount);

CREATE TABLE point_restore_lot (
    id                 BIGINT NOT NULL AUTO_INCREMENT,
    cancel_id          BIGINT NOT NULL,
    reservation_lot_id BIGINT NOT NULL,
    amount             BIGINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_point_restore_lot_cancel FOREIGN KEY (cancel_id) REFERENCES payment_cancel (id),
    CONSTRAINT fk_point_restore_lot_reservation_lot FOREIGN KEY (reservation_lot_id)
        REFERENCES point_reservation_lot (id),
    CONSTRAINT uk_point_restore_lot UNIQUE (cancel_id, reservation_lot_id),
    CONSTRAINT chk_point_restore_lot_amount CHECK (amount > 0)
);

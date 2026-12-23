-- Phase 3 포인트 스키마 (설계 5.1)
-- 식별자 문자열 컬럼은 기존처럼 utf8mb4_0900_bin을 명시한다.

CREATE TABLE point_account (
    member_id  BIGINT      NOT NULL,
    balance    BIGINT      NOT NULL,
    reserved   BIGINT      NOT NULL,
    version    BIGINT      NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (member_id),
    CONSTRAINT chk_point_account_amounts CHECK (balance >= reserved AND reserved >= 0)
);

CREATE TABLE point_lot (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    member_id     BIGINT      NOT NULL,
    earn_ref      VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    earned_amount BIGINT      NOT NULL,
    remaining     BIGINT      NOT NULL,
    reserved      BIGINT      NOT NULL,
    expires_at    DATETIME(6) NOT NULL,
    created_at    DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_point_lot_earn_ref UNIQUE (earn_ref),
    INDEX idx_point_lot_member_expires (member_id, expires_at, id),
    -- 회원의 Lot을 ID 순서로 잠그기 위한 인덱스. 설계 5.1 표에 없는 추가 인덱스다
    INDEX idx_point_lot_member_id (member_id, id),
    CONSTRAINT chk_point_lot_amounts CHECK (earned_amount > 0 AND remaining >= reserved AND reserved >= 0
        AND remaining <= earned_amount)
);

CREATE TABLE point_ledger (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    member_id  BIGINT      NOT NULL,
    action     VARCHAR(16) NOT NULL,
    delta      BIGINT      NOT NULL,
    ref_type   VARCHAR(16) NOT NULL,
    ref_id     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_point_ledger_ref_action UNIQUE (ref_type, ref_id, action),
    INDEX idx_point_ledger_member_created_at (member_id, created_at),
    CONSTRAINT chk_point_ledger_delta CHECK (delta <> 0)
);

CREATE TABLE point_reservation (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    leg_id     BIGINT      NOT NULL,
    member_id  BIGINT      NOT NULL,
    amount     BIGINT      NOT NULL,
    status     VARCHAR(16) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    version    BIGINT      NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_point_reservation_leg UNIQUE (leg_id),
    CONSTRAINT fk_point_reservation_leg FOREIGN KEY (leg_id) REFERENCES payment_leg (id),
    CONSTRAINT chk_point_reservation_status CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED', 'RESTORED'))
);

CREATE TABLE point_reservation_lot (
    id             BIGINT NOT NULL AUTO_INCREMENT,
    reservation_id BIGINT NOT NULL,
    lot_id         BIGINT NOT NULL,
    amount         BIGINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_point_reservation_lot UNIQUE (reservation_id, lot_id),
    CONSTRAINT fk_point_reservation_lot_reservation FOREIGN KEY (reservation_id) REFERENCES point_reservation (id),
    CONSTRAINT fk_point_reservation_lot_lot FOREIGN KEY (lot_id) REFERENCES point_lot (id),
    CONSTRAINT chk_point_reservation_lot_amount CHECK (amount > 0)
);

-- 원거래 조회·잠금 키를 취소 테이블과 같은 비교 규칙(대소문자 구분)으로 맞추고 유일 인덱스를 둔다.
-- V1의 기본 collation(utf8mb4_0900_ai_ci)은 대소문자를 무시해, 변형된 ID로 원거래를 잠그고도
-- 취소 테이블(bin)에서는 기존 성공 취소를 놓칠 수 있다. V1은 수정하지 않고 여기서 바꾼다.
ALTER TABLE mock_authorization
    MODIFY COLUMN ext_tx_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD CONSTRAINT uk_mock_authorization_ext_tx_id UNIQUE (ext_tx_id);

-- Mock 결제사의 취소 판정 기록. cancel_request_id 행 하나가 판정의 유일한 근거다.
-- canceled_original_ext_tx_id는 CANCELED일 때만 값이 채워져, 원거래당 성공 취소를 1건으로 제한하는 2차 방어선이다.
CREATE TABLE mock_cancellation (
    cancel_request_id           VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    original_ext_tx_id          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    status                      VARCHAR(16)  NOT NULL,
    amount                      BIGINT       NULL,
    cancel_ext_tx_id            VARCHAR(64)  NULL,
    reject_code                 VARCHAR(64)  NULL,
    requested_at                DATETIME(6)  NOT NULL,
    created_at                  DATETIME(6)  NOT NULL,
    updated_at                  DATETIME(6)  NOT NULL,
    canceled_original_ext_tx_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN status = 'CANCELED' THEN original_ext_tx_id END) STORED,
    PRIMARY KEY (cancel_request_id),
    CONSTRAINT uk_mock_cancellation_canceled_original UNIQUE (canceled_original_ext_tx_id)
) ENGINE = InnoDB;

CREATE INDEX idx_mock_cancellation_original ON mock_cancellation (original_ext_tx_id);

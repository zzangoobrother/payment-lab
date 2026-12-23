-- Mock 결제사의 매입 청구 접수 기록. request_id 행 하나가 접수 판정의 유일한 근거다.
-- purchase_original, refund_cancel은 ACCEPTED일 때만 값이 채워져, 원승인당 PURCHASE와 취소당 REFUND를 1건으로 제한한다.
CREATE TABLE mock_acquisition (
    request_id              VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    kind                    VARCHAR(16)  NOT NULL,
    original_ext_tx_id      VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    cancel_ext_tx_id        VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    amount                  BIGINT       NOT NULL,
    merchant_id             VARCHAR(32)  NOT NULL,
    requested_business_date DATE         NOT NULL,
    status                  VARCHAR(16)  NOT NULL,
    reject_code             VARCHAR(64)  NULL,
    acquisition_date        DATE         NULL,
    result_status           VARCHAR(16)  NULL, -- ACQUIRED | REJECTED | NONE
    external_acquisition_id VARCHAR(64)  NULL,
    accepted_at             DATETIME(6)  NOT NULL, -- 처음 접수한 시각(거절 행 포함)
    purchase_original       VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN kind = 'PURCHASE' AND status = 'ACCEPTED' THEN original_ext_tx_id END) STORED,
    refund_cancel           VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN kind = 'REFUND' AND status = 'ACCEPTED' THEN cancel_ext_tx_id END) STORED,
    PRIMARY KEY (request_id),
    CONSTRAINT uk_mock_acquisition_purchase_original UNIQUE (purchase_original),
    CONSTRAINT uk_mock_acquisition_refund_cancel UNIQUE (refund_cancel)
) ENGINE = InnoDB;

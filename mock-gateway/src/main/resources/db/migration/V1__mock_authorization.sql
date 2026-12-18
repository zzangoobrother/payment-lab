-- Mock 결제사의 승인 판정 기록. requestId 행 하나가 판정의 유일한 근거다.
CREATE TABLE mock_authorization (
    request_id   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    status       VARCHAR(16)  NOT NULL,
    amount       BIGINT       NULL,
    ext_tx_id    VARCHAR(64)  NULL,
    decline_code VARCHAR(64)  NULL,
    requested_at DATETIME(6)  NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (request_id)
) ENGINE = InnoDB;

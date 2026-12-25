-- 영업일 닫기와 지급 그룹.
-- 닫힘 행은 하나뿐이며, 접수는 공유 잠금으로 읽고 닫기는 배타 잠금으로 잡아 둘을 직렬화한다.
CREATE TABLE mock_settlement_close (
    id             TINYINT NOT NULL,
    closed_through DATE    NULL, -- 마지막으로 닫힌 영업일. 닫은 적이 없으면 NULL
    PRIMARY KEY (id),
    CONSTRAINT ck_mock_settlement_close_single CHECK (id = 1)
) ENGINE = InnoDB;

INSERT INTO mock_settlement_close (id, closed_through) VALUES (1, NULL);

-- (가맹점, 매입 영업일)마다 지급 그룹 하나. 금액과 지급 예정일은 영업일을 닫을 때 확정해 저장한다.
CREATE TABLE mock_payout_group (
    payout_group_id  VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    merchant_id      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    acquisition_date DATE        NOT NULL,
    gross_amount     BIGINT      NULL,
    fee_amount       BIGINT      NULL,
    net_amount       BIGINT      NULL,
    expected_date    DATE        NULL,
    closed_at        DATETIME(6) NULL,
    PRIMARY KEY (payout_group_id),
    CONSTRAINT uk_mock_payout_group_merchant_date UNIQUE (merchant_id, acquisition_date)
) ENGINE = InnoDB;

ALTER TABLE mock_acquisition
    ADD COLUMN payout_group_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD INDEX idx_mock_acquisition_payout_group (payout_group_id);

-- 이미 매입된 행도 그룹에 속해야 한다. 가맹점 ID는 바이트로 구분한다.
INSERT INTO mock_payout_group (payout_group_id, merchant_id, acquisition_date)
SELECT CONCAT('MIG-PG-', UUID()), merchant_id COLLATE utf8mb4_0900_bin, acquisition_date
FROM mock_acquisition
WHERE result_status = 'ACQUIRED'
GROUP BY merchant_id COLLATE utf8mb4_0900_bin, acquisition_date;

UPDATE mock_acquisition a
    JOIN mock_payout_group g
        ON g.merchant_id = a.merchant_id COLLATE utf8mb4_0900_bin AND g.acquisition_date = a.acquisition_date
SET a.payout_group_id = g.payout_group_id
WHERE a.result_status = 'ACQUIRED';

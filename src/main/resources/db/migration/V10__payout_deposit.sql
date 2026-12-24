-- Phase 4b: 원천 파일의 최종본 표시, 매입 결과의 원승인·지급 그룹 ID, 지급 예정·은행 입금·수수료 정책 (설계 5.3)
-- 식별자 문자열 컬럼은 V9처럼 utf8mb4_0900_bin을 명시한다.

-- 4a 형식의 중단(LOADING) 파일은 새 파서로 끝낼 수 없다. 남아 있으면 여기서 실패해 아무것도 바뀌지 않는다.
-- 확인만 하는 임시 제약이므로 바로 지운다. 그런 파일은 4a 버전에서 같은 파일을 다시 적재해 끝낸 뒤 올린다.
ALTER TABLE import_file ADD CONSTRAINT chk_import_file_v10_no_loading CHECK (status <> 'LOADING');
ALTER TABLE import_file DROP CHECK chk_import_file_v10_no_loading;

ALTER TABLE import_file
    ADD COLUMN completeness VARCHAR(8) NULL;

-- 4a의 매입 결과 파일은 영업일 닫힘과 무관하게 만들어졌으므로 PARTIAL이다. REJECTED는 비워 둔다
UPDATE import_file
SET completeness = CASE source_type WHEN 'TRANSACTIONS' THEN 'FINAL' WHEN 'ACQUISITIONS' THEN 'PARTIAL' END
WHERE status <> 'REJECTED';

-- IS NOT NULL이 없으면 NULL일 때 식이 UNKNOWN이 되어 CHECK를 통과한다
ALTER TABLE import_file
    ADD CONSTRAINT chk_import_file_completeness CHECK (
        (status = 'REJECTED' AND completeness IS NULL)
        OR (status <> 'REJECTED' AND completeness IS NOT NULL AND completeness IN ('FINAL', 'PARTIAL')));

-- 기존 행은 둘 다 비어 있다
ALTER TABLE acquisition_record
    ADD COLUMN original_ext_tx_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD COLUMN payout_group_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD INDEX idx_acquisition_record_payout_group (provider, payout_group_id);

CREATE TABLE payout_record (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    provider        VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payout_group_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    merchant_id     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    business_date   DATE        NOT NULL,
    expected_date   DATE        NOT NULL,
    net_amount      BIGINT      NOT NULL,
    fee_amount      BIGINT      NOT NULL,
    currency        CHAR(3)     NOT NULL,
    status          VARCHAR(16) NOT NULL,
    import_file_id  BIGINT      NOT NULL,
    line_no         INT         NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_payout_record_fee_amount CHECK (fee_amount >= 0),
    CONSTRAINT chk_payout_record_currency CHECK (currency = 'KRW'),
    CONSTRAINT fk_payout_record_file FOREIGN KEY (import_file_id) REFERENCES import_file (id),
    CONSTRAINT uk_payout_record_group UNIQUE (provider, payout_group_id),
    INDEX idx_payout_record_business_date (provider, business_date)
);

CREATE TABLE deposit_record (
    id                  BIGINT       NOT NULL AUTO_INCREMENT,
    bank_account_ref    VARCHAR(32)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    bank_transaction_id VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payout_ref          VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    actual_date         DATE         NOT NULL,
    amount              BIGINT       NOT NULL,
    import_file_id      BIGINT       NOT NULL,
    line_no             INT          NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_deposit_record_amount CHECK (amount > 0),
    CONSTRAINT fk_deposit_record_file FOREIGN KEY (import_file_id) REFERENCES import_file (id),
    CONSTRAINT uk_deposit_record_bank_transaction UNIQUE (bank_account_ref, bank_transaction_id),
    INDEX idx_deposit_record_payout_ref (payout_ref)
);

-- 수수료 정책 버전. 활성 행은 최대 하나다(V5의 route_policy_version과 같은 방식)
CREATE TABLE settlement_policy_version (
    version       VARCHAR(32) NOT NULL,
    active        BOOLEAN     NOT NULL,
    created_at    DATETIME(6) NOT NULL,
    active_marker TINYINT GENERATED ALWAYS AS (CASE WHEN active THEN 1 END) STORED,
    PRIMARY KEY (version),
    CONSTRAINT uk_settlement_policy_version_active UNIQUE (active_marker)
);

CREATE TABLE settlement_fee_rule (
    version  VARCHAR(32)  NOT NULL,
    provider VARCHAR(16)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    fee_rate DECIMAL(7,6) NOT NULL,
    PRIMARY KEY (version, provider),
    CONSTRAINT fk_settlement_fee_rule_version FOREIGN KEY (version) REFERENCES settlement_policy_version (version),
    CONSTRAINT chk_settlement_fee_rule_rate CHECK (fee_rate >= 0 AND fee_rate < 1)
);

INSERT INTO settlement_policy_version (version, active, created_at) VALUES ('1', TRUE, UTC_TIMESTAMP(6));
INSERT INTO settlement_fee_rule (version, provider, fee_rate) VALUES
    ('1', 'A', 0.015000),
    ('1', 'B', 0.015000);

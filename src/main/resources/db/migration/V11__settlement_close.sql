-- Phase 4c: 영업일 마감(회차·대상·항목·항목 행·조정·이슈 종결)과 수수료 정책의 적용 시작일 (설계 5.2)
-- 식별자 문자열 컬럼은 V9·V10처럼 utf8mb4_0900_bin을 명시한다.

-- 4c는 "활성 버전 하나"를 "적용 시작 영업일"로 바꾼다. 비활성 버전이 남아 있으면 언제부터 적용할지 정할 수 없으므로
-- 여기서 실패해 아무것도 바뀌지 않는다. 확인만 하는 임시 제약이라 바로 지운다.
ALTER TABLE settlement_policy_version ADD CONSTRAINT chk_settlement_policy_version_v11_all_active CHECK (active = TRUE);
ALTER TABLE settlement_policy_version DROP CHECK chk_settlement_policy_version_v11_all_active;

-- 지금 정렬은 대소문자를 구분하지 않아 요율 행과 버전 행의 값이 바이트로는 다를 수 있다. 그대로 정렬을 바꾸면
-- 외래키를 다시 걸 때 실패하므로, 외래키가 걸려 있는 동안 버전 행의 값으로 맞춘다
UPDATE settlement_fee_rule r JOIN settlement_policy_version v ON r.version = v.version SET r.version = v.version;

-- 대소문자만 다른 버전이 다른 버전이 되도록 바이트 정렬로 바꾼다. 외래키는 지웠다가 다시 건다
ALTER TABLE settlement_fee_rule
    DROP FOREIGN KEY fk_settlement_fee_rule_version;
ALTER TABLE settlement_fee_rule
    MODIFY COLUMN version VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL;
ALTER TABLE settlement_policy_version
    MODIFY COLUMN version VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL;
ALTER TABLE settlement_fee_rule
    ADD CONSTRAINT fk_settlement_fee_rule_version FOREIGN KEY (version) REFERENCES settlement_policy_version (version);

-- seq는 등록 순서다. 적용 시작일이 같으면 나중에 등록한 버전이 이긴다
ALTER TABLE settlement_policy_version
    DROP INDEX uk_settlement_policy_version_active,
    DROP COLUMN active_marker,
    DROP COLUMN active,
    ADD COLUMN effective_from DATE NULL,
    ADD COLUMN seq BIGINT NOT NULL AUTO_INCREMENT,
    ADD COLUMN registered_by VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD COLUMN reason VARCHAR(200) NULL,
    ADD COLUMN reconciled_at DATETIME(6) NULL,
    ADD CONSTRAINT uk_settlement_policy_version_seq UNIQUE (seq);

-- 기존 버전은 처음부터 적용된 것으로 보고, 이미 그 정책으로 대사했으므로 다시 대사하지 않는다
UPDATE settlement_policy_version
SET effective_from = '1970-01-01', registered_by = 'migration', reason = 'V10 시드', reconciled_at = created_at;

ALTER TABLE settlement_policy_version
    MODIFY COLUMN effective_from DATE NOT NULL,
    MODIFY COLUMN registered_by VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    MODIFY COLUMN reason VARCHAR(200) NOT NULL;

-- 마감 회차. 준비 중(PREPARED)인 회차는 전체에서 하나뿐이다
CREATE TABLE settlement_run (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    business_date   DATE         NOT NULL,
    revision        INT          NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    policy_version  VARCHAR(32)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    snapshot_hash   VARCHAR(64)  NULL,
    item_count      INT          NOT NULL,
    prepared_by     VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    prepare_reason  VARCHAR(200) NOT NULL,
    prepared_at     DATETIME(6)  NOT NULL,
    closed_at       DATETIME(6)  NULL,
    aborted_by      VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    abort_reason    VARCHAR(200) NULL,
    aborted_at      DATETIME(6)  NULL,
    prepared_marker TINYINT GENERATED ALWAYS AS (CASE WHEN status = 'PREPARED' THEN 1 END) STORED,
    PRIMARY KEY (id),
    CONSTRAINT uk_settlement_run_revision UNIQUE (business_date, revision),
    CONSTRAINT uk_settlement_run_prepared UNIQUE (prepared_marker),
    CONSTRAINT chk_settlement_run_status CHECK (status IN ('PREPARED', 'CLOSED', 'ABORTED')),
    CONSTRAINT chk_settlement_run_hash CHECK ((status = 'CLOSED') = (snapshot_hash IS NOT NULL))
);

CREATE TABLE settlement_run_target (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    run_id             BIGINT       NOT NULL,
    source_ref         VARCHAR(400) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    kind               VARCHAR(16)  NOT NULL,
    disposition        VARCHAR(16)  NOT NULL,
    exclusion_reason   VARCHAR(32)  NULL,
    provider           VARCHAR(16)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    payout_group_id    VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    adjustment_id      BIGINT       NULL,
    open_issue_count   INT          NOT NULL,
    closed_issue_count INT          NOT NULL,
    processed          BOOLEAN      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_settlement_run_target_run FOREIGN KEY (run_id) REFERENCES settlement_run (id),
    CONSTRAINT uk_settlement_run_target UNIQUE (run_id, source_ref),
    CONSTRAINT chk_settlement_run_target_reason CHECK ((disposition = 'EXCLUDED') = (exclusion_reason IS NOT NULL))
);

-- 삽입만 한다. adjustment_id에는 외래키를 두지 않는다(settlement_adjustment.target_item_id와 순환하지 않게)
CREATE TABLE settlement_item (
    id                      BIGINT       NOT NULL AUTO_INCREMENT,
    run_id                  BIGINT       NOT NULL,
    kind                    VARCHAR(16)  NOT NULL,
    source_ref              VARCHAR(400) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    provider                VARCHAR(16)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payout_group_id         VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    expected_date           DATE         NULL,
    payout_status           VARCHAR(16)  NULL,
    purchase_sum            BIGINT       NULL,
    refund_sum              BIGINT       NULL,
    our_net                 BIGINT       NULL,
    policy_version          VARCHAR(32)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    fee_rate                DECIMAL(7,6) NULL,
    our_fee                 BIGINT       NULL,
    payout_net              BIGINT       NULL,
    payout_fee              BIGINT       NULL,
    payout_gross            BIGINT       NULL,
    expected_deposit        BIGINT       NULL,
    closed_issue_count      INT          NULL,
    adjustment_id           BIGINT       NULL,
    adjustment_ref          VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    external_acquisition_id VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    amount                  BIGINT       NULL,
    reason                  VARCHAR(200) NULL,
    created_at              DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_settlement_item_run FOREIGN KEY (run_id) REFERENCES settlement_run (id),
    CONSTRAINT uk_settlement_item_source_ref UNIQUE (source_ref),
    CONSTRAINT uk_settlement_item_adjustment UNIQUE (adjustment_id),
    CONSTRAINT chk_settlement_item_kind CHECK (
        (kind = 'GROUP' AND our_net IS NOT NULL AND policy_version IS NOT NULL AND adjustment_id IS NULL)
        OR (kind = 'ADJUSTMENT' AND adjustment_id IS NOT NULL AND amount IS NOT NULL AND our_net IS NULL)),
    INDEX idx_settlement_item_group (provider, payout_group_id, kind)
);

CREATE TABLE settlement_item_line (
    id                      BIGINT      NOT NULL AUTO_INCREMENT,
    item_id                 BIGINT      NOT NULL,
    external_acquisition_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    request_id              VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    kind                    VARCHAR(16) NOT NULL,
    result_amount           BIGINT      NOT NULL,
    request_amount          BIGINT      NULL,
    payment_entry_id        BIGINT      NULL,
    payment_id              BIGINT      NULL,
    counted                 BOOLEAN     NOT NULL,
    exclusion               VARCHAR(32) NULL,
    acquisition_record_id   BIGINT      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_settlement_item_line_item FOREIGN KEY (item_id) REFERENCES settlement_item (id),
    CONSTRAINT uk_settlement_item_line UNIQUE (item_id, external_acquisition_id)
);

CREATE TABLE settlement_adjustment (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    adjustment_ref VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    target_item_id BIGINT       NOT NULL,
    target_line_id BIGINT       NULL,
    amount         BIGINT       NOT NULL,
    reason         VARCHAR(200) NOT NULL,
    created_by     VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    created_at     DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_settlement_adjustment_ref UNIQUE (adjustment_ref),
    CONSTRAINT fk_settlement_adjustment_item FOREIGN KEY (target_item_id) REFERENCES settlement_item (id),
    CONSTRAINT fk_settlement_adjustment_line FOREIGN KEY (target_line_id) REFERENCES settlement_item_line (id),
    CONSTRAINT chk_settlement_adjustment_amount CHECK (amount <> 0)
);

CREATE TABLE issue_closure (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    issue_id        BIGINT       NOT NULL,
    expected_amount BIGINT       NULL,
    actual_amount   BIGINT       NULL,
    reason          VARCHAR(200) NOT NULL,
    adjustment_id   BIGINT       NULL,
    closed_by       VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    closed_at       DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_issue_closure_issue FOREIGN KEY (issue_id) REFERENCES reconciliation_issue (id),
    CONSTRAINT fk_issue_closure_adjustment FOREIGN KEY (adjustment_id) REFERENCES settlement_adjustment (id),
    INDEX idx_issue_closure_issue (issue_id)
);

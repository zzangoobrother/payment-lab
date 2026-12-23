-- Phase 4a 정산 스키마: 매입 청구, 원천 적재, 대사 이슈, 작업 실행 (설계 5.4)
-- 식별자 문자열 컬럼은 기존처럼 utf8mb4_0900_bin을 명시한다.

-- 작업 시작을 직렬화하는 잠금 행. 한 행뿐이며 지우지 않는다
CREATE TABLE settlement_job_lock (
    id TINYINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_settlement_job_lock_id CHECK (id = 1)
);

INSERT INTO settlement_job_lock (id) VALUES (1);

CREATE TABLE settlement_job_run (
    id            BIGINT        NOT NULL AUTO_INCREMENT,
    job_type      VARCHAR(32)   NOT NULL,
    business_date DATE          NOT NULL,
    scope         VARCHAR(64)   CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    status        VARCHAR(16)   NOT NULL,
    lease_until   DATETIME(6)   NOT NULL,
    triggered_by  VARCHAR(64)   CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    reason        VARCHAR(200)  NOT NULL,
    summary       VARCHAR(1000) NULL,
    started_at    DATETIME(6)   NOT NULL,
    finished_at   DATETIME(6)   NULL,
    PRIMARY KEY (id),
    INDEX idx_settlement_job_run_status (status),
    INDEX idx_settlement_job_run_type_started (job_type, started_at)
);

CREATE TABLE acquisition_request (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    request_id       VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payment_entry_id BIGINT      NOT NULL,
    kind             VARCHAR(16) NOT NULL,
    provider         VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    merchant_id      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    amount           BIGINT      NOT NULL,
    status           VARCHAR(16) NOT NULL,
    reject_code      VARCHAR(64) NULL,
    business_date    DATE        NOT NULL,
    submit_count     INT         NOT NULL,
    submitted_at     DATETIME(6) NULL,
    version          BIGINT      NOT NULL,
    created_at       DATETIME(6) NOT NULL,
    updated_at       DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_acquisition_request_request_id UNIQUE (request_id),
    CONSTRAINT uk_acquisition_request_entry UNIQUE (payment_entry_id),
    CONSTRAINT fk_acquisition_request_entry FOREIGN KEY (payment_entry_id) REFERENCES payment_entry (id),
    CONSTRAINT chk_acquisition_request_amount CHECK (amount > 0),
    INDEX idx_acquisition_request_provider_status (provider, status, business_date),
    INDEX idx_acquisition_request_updated_at (updated_at),
    INDEX idx_acquisition_request_business_date (business_date)
);

CREATE TABLE import_file (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    source_type     VARCHAR(16) NOT NULL,
    source          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    business_date   DATE        NOT NULL,
    content_hash    CHAR(64)    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    content         LONGBLOB    NOT NULL,
    row_count       INT         NOT NULL,
    inserted_count  INT         NOT NULL,
    duplicate_count INT         NOT NULL,
    conflict_count  INT         NOT NULL,
    status          VARCHAR(16) NOT NULL,
    reject_reason   VARCHAR(64) NULL,
    imported_by     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    created_at      DATETIME(6) NOT NULL,
    completed_at    DATETIME(6) NULL,
    reconciled_at   DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_import_file_hash UNIQUE (source_type, source, business_date, content_hash),
    INDEX idx_import_file_status (status, reconciled_at)
);

CREATE TABLE provider_transaction_record (
    id                  BIGINT      NOT NULL AUTO_INCREMENT,
    provider            VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    kind                VARCHAR(8)  NOT NULL,
    ext_tx_id           VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    merchant_request_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    original_ext_tx_id  VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    amount              BIGINT      NOT NULL,
    occurred_at         DATETIME(6) NOT NULL,
    business_date       DATE        NOT NULL,
    import_file_id      BIGINT      NOT NULL,
    line_no             INT         NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_provider_transaction_amount CHECK (amount > 0),
    CONSTRAINT fk_provider_transaction_file FOREIGN KEY (import_file_id) REFERENCES import_file (id),
    CONSTRAINT uk_provider_transaction UNIQUE (provider, kind, ext_tx_id),
    INDEX idx_provider_transaction_request (provider, kind, merchant_request_id)
);

CREATE TABLE acquisition_record (
    id                      BIGINT      NOT NULL AUTO_INCREMENT,
    provider                VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    external_acquisition_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    request_id              VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    kind                    VARCHAR(16) NOT NULL,
    amount                  BIGINT      NOT NULL,
    status                  VARCHAR(16) NOT NULL,
    reject_code             VARCHAR(64) NULL,
    acquired_at             DATETIME(6) NOT NULL,
    business_date           DATE        NOT NULL,
    preceded_submission     BOOLEAN     NOT NULL,
    import_file_id          BIGINT      NOT NULL,
    line_no                 INT         NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_acquisition_record_amount CHECK (amount > 0),
    CONSTRAINT fk_acquisition_record_file FOREIGN KEY (import_file_id) REFERENCES import_file (id),
    CONSTRAINT uk_acquisition_record UNIQUE (provider, external_acquisition_id),
    INDEX idx_acquisition_record_request (provider, request_id)
);

CREATE TABLE reconciliation_issue (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    stage           VARCHAR(16)  NOT NULL,
    source_ref      VARCHAR(400) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    issue_type      VARCHAR(40)  NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    expected_amount BIGINT       NULL,
    actual_amount   BIGINT       NULL,
    difference      BIGINT       NULL,
    provider        VARCHAR(16)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    payment_id      BIGINT       NULL,
    business_date   DATE         NOT NULL,
    detail          VARCHAR(500) NULL,
    first_seen_at   DATETIME(6)  NOT NULL,
    last_seen_at    DATETIME(6)  NOT NULL,
    resolved_at     DATETIME(6)  NULL,
    resolution_ref  VARCHAR(400) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    version         BIGINT       NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_reconciliation_issue UNIQUE (stage, source_ref, issue_type),
    INDEX idx_reconciliation_issue_status (status, stage)
);

-- Phase 4d: 실행 기록의 실패 코드·실패 상세, 파일을 내려받은 시각, 일별 체인의 영업일과 주기 상태 (설계 5.2)

-- 실패한 실행에만 적는다. 값은 정해진 이름과 날짜·숫자 ID뿐이다
ALTER TABLE settlement_job_run
    ADD COLUMN failure_code VARCHAR(64) NULL,
    ADD COLUMN failure_detail VARCHAR(255) NULL,
    ADD CONSTRAINT chk_settlement_job_run_failure
        CHECK (status = 'FAILED' OR (failure_code IS NULL AND failure_detail IS NULL));

-- 이 바이트를 결제사에서 내려받은 마지막 시각. 업로드로만 들어온 파일과 V12 이전의 행은 비어 있다
ALTER TABLE import_file ADD COLUMN downloaded_at DATETIME(6) NULL;

CREATE TABLE settlement_schedule_day (
    business_date   DATE          NOT NULL,
    status          VARCHAR(16)   NOT NULL,
    attempts        INT           NOT NULL,
    next_attempt_at DATETIME(6)   NOT NULL,
    last_attempt_at DATETIME(6)   NULL,
    last_detail     VARCHAR(1000) NULL,
    opened_at       DATETIME(6)   NOT NULL,
    finished_at     DATETIME(6)   NULL,
    PRIMARY KEY (business_date),
    CONSTRAINT chk_settlement_schedule_day_status CHECK (status IN ('OPEN', 'DONE', 'EXPIRED')),
    CONSTRAINT chk_settlement_schedule_day_attempts CHECK (attempts >= 0),
    INDEX idx_settlement_schedule_day_due (status, next_attempt_at)
);

-- 주기 lease와 미완료 회차 이어 가기의 재시도 상태. 행은 하나뿐이다
CREATE TABLE settlement_schedule_state (
    id                       TINYINT     NOT NULL,
    lease_owner              VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    lease_until              DATETIME(6) NULL,
    resume_settlement_run_id BIGINT      NULL,
    resume_attempts          INT         NOT NULL,
    resume_next_at           DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_settlement_schedule_state_id CHECK (id = 1)
);

INSERT INTO settlement_schedule_state (id, resume_attempts) VALUES (1, 0);

-- Phase 2a 미확정 승인 복구 스키마
-- 기존 행은 계약 버전을 알 수 없으므로 LEGACY로 둔다. 새 행은 앱이 값을 항상 명시한다.
ALTER TABLE payment_attempt
    ADD COLUMN gateway_contract VARCHAR(16) NOT NULL DEFAULT 'LEGACY';

CREATE TABLE recovery_task (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    attempt_id   BIGINT       NOT NULL,
    task_type    VARCHAR(32)  NOT NULL,
    state        VARCHAR(16)  NOT NULL,
    retry_count  INT          NOT NULL,
    next_run_at  DATETIME(6)  NOT NULL,
    lease_owner  VARCHAR(64)  NULL,
    lease_until  DATETIME(6)  NULL,
    last_outcome VARCHAR(32)  NULL,
    alerted_at   DATETIME(6)  NULL,
    version      BIGINT       NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    updated_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_recovery_task_attempt FOREIGN KEY (attempt_id) REFERENCES payment_attempt (id),
    CONSTRAINT uk_recovery_task_attempt_type UNIQUE (attempt_id, task_type),
    INDEX idx_recovery_task_state_next_run (state, next_run_at)
);

-- 미해결(SENDING/UNKNOWN) 기존 Attempt마다 조회 작업을 만든다
INSERT INTO recovery_task (attempt_id, task_type, state, retry_count, next_run_at, version, created_at, updated_at)
SELECT a.id, 'INQUIRE_AUTHORIZATION', 'PENDING', 0,
       COALESCE(a.next_check_at, a.lease_until, a.created_at), 0, a.updated_at, a.updated_at
FROM payment_attempt a
WHERE a.status IN ('SENDING', 'UNKNOWN');

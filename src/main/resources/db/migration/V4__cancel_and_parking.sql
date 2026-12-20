-- Phase 2b 취소·격리 스키마

-- 반영 실패 횟수와 격리(PARKED) 기록. 기존 행은 횟수 0, 격리 이력 없음으로 시작한다.
ALTER TABLE recovery_task
    ADD COLUMN apply_failure_count INT         NOT NULL DEFAULT 0,
    ADD COLUMN last_failure        VARCHAR(32) NULL,
    ADD COLUMN parked_at           DATETIME(6) NULL,
    ADD CONSTRAINT chk_recovery_task_parked CHECK (state <> 'PARKED' OR parked_at IS NOT NULL);

-- Leg당 같은 action의 원장은 하나만 둔다(전액 취소는 Leg당 한 번)
ALTER TABLE payment_entry
    ADD CONSTRAINT uk_payment_entry_leg_action UNIQUE (leg_id, action);

-- 운영자 조치 감사 기록
CREATE TABLE ops_audit_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    operator_id  VARCHAR(64)  NOT NULL,
    action       VARCHAR(32)  NOT NULL,
    target_type  VARCHAR(32)  NOT NULL,
    target_id    BIGINT       NOT NULL,
    before_state VARCHAR(16)  NOT NULL,
    after_state  VARCHAR(16)  NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_ops_audit_log_target (target_type, target_id)
);

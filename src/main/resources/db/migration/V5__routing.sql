-- Phase 2c 다중 결제사 라우팅 스키마

-- 라우팅 정책 버전. 활성 행은 최대 하나다(active_marker는 활성일 때만 1, UNIQUE는 NULL을 여러 개 허용한다)
CREATE TABLE route_policy_version (
    version       VARCHAR(32) NOT NULL,
    active        BOOLEAN     NOT NULL,
    created_at    DATETIME(6) NOT NULL,
    active_marker TINYINT GENERATED ALWAYS AS (CASE WHEN active THEN 1 END) STORED,
    PRIMARY KEY (version),
    CONSTRAINT uk_route_policy_version_active UNIQUE (active_marker)
);

CREATE TABLE route_policy_rule (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    version    VARCHAR(32) NOT NULL,
    card_group VARCHAR(16) NOT NULL,
    channel    VARCHAR(16) NOT NULL,
    provider   VARCHAR(16) NOT NULL,
    priority   INT         NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_route_policy_rule_version FOREIGN KEY (version) REFERENCES route_policy_version (version),
    CONSTRAINT uk_route_policy_rule_priority UNIQUE (version, card_group, channel, priority),
    CONSTRAINT uk_route_policy_rule_provider UNIQUE (version, card_group, channel, provider)
);

-- 시드: 일반은 A 우선, PREMIUM은 B 우선
INSERT INTO route_policy_version (version, active, created_at) VALUES ('2026-12-20.1', TRUE, NOW(6));
INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES
    ('2026-12-20.1', '*',       '*', 'A', 1),
    ('2026-12-20.1', '*',       '*', 'B', 2),
    ('2026-12-20.1', 'PREMIUM', '*', 'B', 1),
    ('2026-12-20.1', 'PREMIUM', '*', 'A', 2);

-- 기존 결제는 GENERAL로 본다
ALTER TABLE payment
    ADD COLUMN card_group VARCHAR(16) NOT NULL DEFAULT 'GENERAL';

-- 시도가 따른 정책 버전과 미전송 사유. 기존 NOT_SENT 행은 확정 미처리로 채운다
ALTER TABLE payment_attempt
    ADD COLUMN route_policy_version VARCHAR(32) NULL,
    ADD COLUMN not_sent_reason      VARCHAR(32) NULL;

UPDATE payment_attempt SET not_sent_reason = 'CONFIRMED_NOT_PROCESSED' WHERE status = 'NOT_SENT';

ALTER TABLE payment_attempt
    ADD CONSTRAINT chk_payment_attempt_not_sent_reason CHECK (status <> 'NOT_SENT' OR not_sent_reason IS NOT NULL);

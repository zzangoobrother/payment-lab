-- Phase 5b: 대사 이슈가 OPEN이 된 시각을 남긴다(처리시간 = resolved_at - opened_at). 기존 행은 알 수 없어 비워 둔다.
-- 적용 전에 옛 버전 앱을 모두 내린다. 옛 앱은 이 컬럼을 몰라, 새 앱이 끝낸 이슈를 다시 열 때 앞선 opened_at을 남긴다.
-- 그러면 끝나 있던 기간까지 처리시간에 들어간다.
ALTER TABLE reconciliation_issue
    ADD COLUMN opened_at DATETIME(6) NULL,
    ADD INDEX idx_reconciliation_issue_opened_resolved (opened_at, resolved_at);

-- HELD 예약을 셀 때 전체를 읽지 않게 한다
ALTER TABLE point_reservation
    ADD INDEX idx_point_reservation_status_created (status, created_at);

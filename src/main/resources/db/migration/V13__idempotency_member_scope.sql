-- Phase 5a: 멱등성 범위를 회원별로 나눈다. 기존 ONLINE 행을 결제의 회원 범위로 옮긴다(결제 생성·취소 모두, POS는 그대로).
-- 적용 전에 옛 버전 앱을 모두 내린다. 적용 뒤에 옛 앱이 쓴 'ONLINE' 행은 새 앱이 찾지 못한다.
UPDATE idempotency_request r
JOIN payment p ON p.id = r.payment_id
SET r.client_scope = CONCAT('ONLINE:', p.member_id)
WHERE r.client_scope = 'ONLINE';

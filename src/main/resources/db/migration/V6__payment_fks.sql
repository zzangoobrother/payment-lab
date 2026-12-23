-- M-6: 멱등 행과 주문의 활성 결제가 실제 결제를 가리키도록 FK를 추가한다.
-- FK만 따로 되돌릴 수 있게 포인트 스키마(V7)와 분리한다.
-- 고아 행이 있으면 마이그레이션이 실패해야 하므로 정리 SQL은 넣지 않는다.

ALTER TABLE idempotency_request
    ADD CONSTRAINT fk_idempotency_request_payment FOREIGN KEY (payment_id) REFERENCES payment (id);

ALTER TABLE orders
    ADD CONSTRAINT fk_orders_active_payment FOREIGN KEY (active_payment_id) REFERENCES payment (id);

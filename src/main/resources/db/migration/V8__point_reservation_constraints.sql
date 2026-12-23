-- Phase 3 Task 2 외부 리뷰 반영: point_reservation이 허용하는 값을 Java 도메인과 맞춘다.
-- 금액은 양수만 허용하고, 상태는 대소문자를 구분해 chk_point_reservation_status가 enum 이름만 받게 한다.
-- 한 문장으로 실행하므로 기존 데이터가 제약을 위반하면 아무것도 바뀌지 않고 실패한다(데이터는 고치지 않는다).

ALTER TABLE point_reservation
    MODIFY status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    ADD CONSTRAINT chk_point_reservation_amount CHECK (amount > 0);

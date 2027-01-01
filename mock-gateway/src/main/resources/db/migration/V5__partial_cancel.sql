-- 한 원승인에 성공한 취소를 여러 건 둘 수 있게, 1건으로 제한하던 유일 제약과 생성 열을 없앤다.
-- 한도는 원거래 행을 잠근 채 성공한 취소의 합으로 판정한다. idx_mock_cancellation_original은 그 합 조회에 쓴다.
ALTER TABLE mock_cancellation
    DROP INDEX uk_mock_cancellation_canceled_original,
    DROP COLUMN canceled_original_ext_tx_id;

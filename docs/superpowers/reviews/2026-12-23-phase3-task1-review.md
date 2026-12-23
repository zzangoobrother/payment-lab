# Phase 3 Task 1 코드 리뷰 — M-6 결제 참조 FK 추가

2026-12-23 · 커밋 `bf2778c` · **승인** · P1 0건, P2 0건, P3 0건

## Claude Code 작업 요청

[구현 계획 Task 1](../plans/2026-12-23-phase3-point.md#L44)은 추가 수정 없이 완료 처리해도 된다. 진행 상황을 기록할 때는 아래의 기존 테스트 결과와 리뷰에서 직접 확인한 범위를 구분한다. 후속 Task의 구현은 이번 승인 범위에서 제외한다.

## 승인 근거

- [V6 마이그레이션](../../../src/main/resources/db/migration/V6__payment_fks.sql)은 `idempotency_request.payment_id`와 `orders.active_payment_id`가 `payment.id`를 참조하도록 강제한다. 고아 행을 자동 삭제하지 않는다. [결정 기록](../../spec/decisions.md)에는 두 번째 ALTER TABLE 실패 시 남은 FK와 Flyway 이력을 복구하는 절차도 있다.
- 신규 결제에서는 같은 TX1에서 부모 Payment를 생성한다. 취소에서는 진행 중인 취소에 새 멱등 키를 등록할 때도 Payment를 먼저 잠근다. 검토한 경로에서 FK 검사로 인한 잠금 순서 역전은 발견하지 못했다.
- [IntegrationTest](../../../src/test/java/com/paymentlab/support/IntegrationTest.java)는 두 자식 테이블을 payment보다 먼저 정리한다. [SchemaConstraintTest](../../../src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java#L197)는 두 FK의 MySQL 오류 코드와 제약 이름, 실패한 멱등 행의 미저장, 유효한 주문 참조 성공을 확인한다.
- [SqlFailureSummary](../../../src/main/java/com/paymentlab/shared/logging/SqlFailureSummary.java)에 제약 이름 두 개를 등록했다. [SqlFailureSummaryMysqlTest](../../../src/test/java/com/paymentlab/shared/logging/SqlFailureSummaryMysqlTest.java)는 실제 결제 ID를 사용해 기존 멱등 키 유일 제약 위반을 계속 검증한다.

두 FK는 참조 대상의 존재를 보장한다. 주문과 결제의 소속 일치는 기존 애플리케이션이 검증할 책임으로 남으며 M-6 범위에 부합한다.

## 검증 범위

`git diff --check bf2778c^ bf2778c`는 통과했다. 리뷰 당시 HEAD는 Task 5까지 진행된 `23885df`였다. 아래 수치는 워크스페이스에 남아 있던 테스트 리포트에서 확인했다.

| 테스트 | 실행 | 실패 | 오류 |
|---|---:|---:|---:|
| SchemaConstraintTest | 10 | 0 | 0 |
| PaymentConcurrencyAcceptanceTest | 5 | 0 | 0 |
| SqlFailureSummaryMysqlTest | 1 | 0 | 0 |
| 합계 | 16 | 0 | 0 |

결정 기록에는 T01·T02 3회 반복과 전체 테스트 통과가 명시돼 있다. 이번 리뷰에서는 Task 1 커밋을 별도로 체크아웃하거나 테스트를 재실행하지 않아 해당 반복 결과를 독립적으로 검증하지 않았다.

# Phase 2c Task 2 코드 리뷰 — V5와 시도 전이

2026-12-20 · 3e0b5fe · High 0건, Medium 1건, Low 1건

## Claude Code 작업 요청

[구현 계획 Task 2](../plans/2026-12-20-phase2c-routing.md#L81)와 대조해 아래 항목을 검토하고 타당한 내용을 코드와 테스트에 반영한다. 기존 승인·취소의 조회 확정 경로와 LEGACY 제한은 유지한다.

## M-1. 미확정 시도도 연결 실패로 확정할 수 있다

[PaymentAttempt L181–191](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L181) · [AttemptResultApplier L60–78](../../../src/main/java/com/paymentlab/payment/application/AttemptResultApplier.java#L60)

markNotSent는 모든 사유에 SENDING과 UNKNOWN을 허용한다. 승인 응답 유실로 Payment·Leg·Attempt가 모두 UNKNOWN일 때 allRoutesNotSent에 CONNECT_FAILED를 넘기면 소속과 활성 ID 검사를 통과하고 세 객체가 FAILED·FAILED·NOT_SENT로 바뀐다. 조회 없이 재결제가 가능해질 수 있다. 현재 새 메서드의 운영 호출부는 없고 기존 AttemptLocker도 SENDING을 확인하므로 향후 연동 시 발생 가능한 도메인 오용이다.

- CONNECT_FAILED, CIRCUIT_OPEN, BULKHEAD_FULL은 WINDOWED 승인 SENDING에만 허용한다. 취소 및 UNKNOWN은 기존 조회 확정 사유 CONFIRMED_NOT_PROCESSED만 허용한다.
- allRoutesNotSent도 closeForFailover와 동일하게 조회 확정 사유를 거부한다. 상태 변경 전에 검증한다.
- UNKNOWN 승인과 SENDING 취소에 라우팅 사유를 주면 상태·사유·다음 조회 시각이 그대로인지, 조회 확정은 여전히 성공하는지 검증한다. allRoutesNotSent에 조회 확정 사유를 넘긴 경우 세 객체 모두 변경되지 않아야 한다.

## L-1. 기존 데이터에 적용되는 V5 기본값과 보정이 검증되지 않는다

[RoutingSchemaTest L91–96](../../../src/test/java/com/paymentlab/payment/infrastructure/RoutingSchemaTest.java#L91) · [V5 마이그레이션](../../../src/main/resources/db/migration/V5__routing.sql#L33)

paymentCardGroupDefaultsToGeneral은 PREMIUM을 명시해서 저장한 뒤 PREMIUM을 확인한다. DEFAULT 'GENERAL'이 삭제돼도 통과한다. 새로 만든 시도에 대한 CHECK 테스트도 기존 NOT_SENT 행의 보정 결과를 확인하지 않는다.

- 기존 테스트는 명시한 카드 그룹 저장을 설명하는 이름으로 바꾼다. card_group을 생략한 INSERT가 GENERAL을 저장하는지 확인한다.
- 가능하면 격리된 V4 스키마에 기존 결제와 승인·취소 NOT_SENT 행을 만든 후 V5를 적용해 GENERAL, 기존 시도의 정책 버전 NULL, 두 미전송 사유 CONFIRMED_NOT_PROCESSED를 검증한다.

## 검증

git diff HEAD^ HEAD --check 및 다음 선택 테스트 통과. 전체 회귀 테스트는 실행하지 않았다.

```sh
./gradlew --offline :test --tests '*PaymentAttempt*Test' --tests '*PaymentLegFailoverTest' --tests '*RoutingSchemaTest' --tests '*AttemptResultApplierTest' --tests '*SchemaConstraintTest' --rerun-tasks
```

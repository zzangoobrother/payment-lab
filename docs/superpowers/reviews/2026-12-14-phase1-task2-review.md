# Phase 1 Task 2 코드 리뷰 — 금액 값 타입과 결제 도메인

2026-12-14 · 검토 커밋 `48e2b31` · 변경 파일 20개 · 평가 8.5/10

[구현 계획 Task 2](../plans/2026-12-14-phase1-payment-core.md#task-2-금액-값-타입과-결제-도메인-모델)와 [설계 결정 및 불변식](../../spec/decisions.md)을 기준으로 검토했다. 아래 체크박스는 검토 당시 남은 제안이며, 구현 및 검증을 마친 뒤 체크한다.

## 결론

P0 문제는 발견하지 못했다. Task 3에 들어가기 전에 **승인 ID와 복구 시각 검증, 승인 시도에서 원장 생성, 활성 시도 교체 제한**을 우선 반영하는 것을 권장한다. 현재 공개 메서드는 잘못된 인자로 호출해도 일부 전이를 허용한다. 이후 결제 서비스와 복구 작업자가 같은 도메인 규칙을 따르도록 전이 시점에 검증한다.

## 검증 결과

검토 커밋에서 `./gradlew test --rerun-tasks`를 실행해 30개 테스트가 모두 통과했다.

| 범위 | 통과 |
|---|---:|
| MoneyTest | 7/7 |
| PaymentTest | 7/7 |
| PaymentAttemptTest | 4/4 |
| OrderStubTest | 1/1 |
| MySQL 9.7 Testcontainers 스모크 테스트 | 1/1 |
| Mock Gateway | 10/10 |

Task 2 단위 테스트는 계획대로 19개다. 스모크 테스트에서 애플리케이션이 기동하고 Hibernate 스키마 검증을 통과했다. Flyway 이력에 대한 직접 단언은 V1에만 있다. V2의 유니크 제약, 행 잠금, 실제 저장·조회 동작은 Task 3에서 검증한다.

### 유지할 구현

- [Money](../../../src/main/java/com/paymentlab/shared/money/Money.java)는 음수 생성을 차단하고 덧셈에 `Math.addExact`를 사용한다. 두 피연산자가 모두 0 이상이므로 뺄셈은 long 범위를 벗어나지 않는다. JSON 숫자 변환과 JPA 컨버터도 단위 테스트로 확인했다.
- [Payment](../../../src/main/java/com/paymentlab/payment/domain/Payment.java)의 `markPaid`는 소속, 활성 시도, 승인 상태, 원장 연결, 금액 일치를 확인한다. `sameId`는 미저장 엔티티의 null ID 두 개를 같은 값으로 인정하지 않는다.
- [V2 스키마](../../../src/main/resources/db/migration/V2__payment_core.sql)는 금액 양수 제약, 식별자 대소문자 구분, 멱등 키와 외부 참조의 유일성을 반영했다. 엔티티의 enum과 통화 매핑도 VARCHAR 및 CHAR 컬럼에 맞췄다.

## Task 3 진입 전 권장 작업

- [x] **P1 · 승인 성공 시 외부 거래 ID 검증** — [PaymentAttempt.markSucceeded](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L96)

  현재 null, 빈 문자열, 공백만 있는 문자열도 SUCCEEDED로 전이할 수 있다. 상태를 바꾸기 전에 1~64자의 공백이 아닌 ID인지 확인한다. 잘못된 값이면 예외를 던지고 기존 상태, lease, 다음 조회 시각을 그대로 유지한다. Task 4에서는 계약을 위반한 결제사 응답을 UNKNOWN으로 분류한다.

- [x] **P1 · 미확정 거래의 다음 조회 시각 필수화** — [PaymentAttempt.markUnknown](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L110)

  `markUnknown(null)`을 호출하면 lease와 다음 조회 시각이 모두 사라진다. 이 행은 `next_check_at <= UTC_TIMESTAMP(6)` 조건에 잡히지 않는다. 상태 변경과 lease 해제 전에 `Objects.requireNonNull(nextCheckAt)`으로 검증한다. DB에도 UNKNOWN일 때 조회 시각을 요구하는 CHECK 제약을 검토한다.

- [x] **P1 · 승인 시도에서 원장 참조 생성** — [PaymentEntry.authorized](../../../src/main/java/com/paymentlab/payment/domain/PaymentEntry.java)와 [Payment.markPaid](../../../src/main/java/com/paymentlab/payment/domain/Payment.java#L106)

  현재 호출자가 sourceRef를 임의로 지정할 수 있다. [PaymentTest의 정상 데이터](../../../src/test/java/com/paymentlab/payment/domain/PaymentTest.java)는 MOCKPG의 tx-1 승인에 src-1을 사용해도 통과한다. 같은 외부 거래에 서로 다른 참조를 부여하면 I-05의 UNIQUE 방어가 약해진다.

  `PaymentEntry.authorized(PaymentAttempt attempt, Instant now)`로 변경하고 ID가 있는 SUCCEEDED 승인 시도만 받는다. legId, attemptId, amount를 시도에서 가져오고 sourceRef는 `provider + ":" + extTxId`로 생성한다. 정상 테스트의 기대값은 `MOCKPG:tx-1`이다. `markPaid`에서도 전달받은 원장 참조와 승인 시도의 참조가 일치하는지 확인한다. 변경 시 Task 2 팩토리 계약과 Task 5 TX2 호출부 계획을 함께 갱신한다.

- [x] **P2 · 활성 승인 시도 교체 제한** — [PaymentLeg.assignActiveAttempt](../../../src/main/java/com/paymentlab/payment/domain/PaymentLeg.java)

  현재 승인 완료 후에도 활성 시도 ID를 덮어쓸 수 있다. Phase 1에서는 PROCESSING이고 기존 활성 시도가 없을 때만 최초 할당을 허용한다. 이후 재시도가 필요해지면 허용 조건을 별도로 정의한다.

## 반영 결과

2026-12-14 커밋 `b700dc2`에서 위 4건과 아래 후속 검토 중 0원 거부(P2), `payment_entry.attempt_id` FK(P3)를 반영했다. 추가 회귀 테스트 제안 표의 테스트도 모두 추가했다(Task 2 단위 테스트 19개 → 35개). Payment.start의 합산 오버플로·null 입력도 `AMOUNT_MISMATCH`로 정리했다. 범위를 좁힌 재리뷰에서 모든 항목이 반영됐고 새 결함은 없었다. `./gradlew clean build --rerun-tasks`에서 앱 36개, Mock Gateway 10개 테스트가 통과했다.

남은 항목: Clock 주입(P2)은 Task 5, SENDING 조회 인덱스(P3)는 Phase 2에서 처리한다.

## 후속 검토

| 우선순위 | 시점 | 제안 |
|---|---|---|
| P2 | Task 2~3 | Money.ZERO는 유지한다. PaymentLeg, PaymentAttempt, PaymentEntry, OrderStub 생성 시 0원을 거부해 DB 양수 제약과 맞춘다. Payment.start의 AMOUNT_MISMATCH 계약은 유지한다. |
| P3 | Task 3 | payment_entry.attempt_id에서 payment_attempt.id로 nullable FK 추가를 검토한다. 같은 Leg 소속인지는 도메인에서 계속 검증한다. |
| P2 | Task 5 | PaymentAttempt의 @PreUpdate에서 Instant.now()를 호출하는 방식과 Payment의 외부 시각 주입 방식을 통일한다. 서비스에 Clock을 주입하고 TX2에서 같은 시각을 전달한다. |
| P3 | Phase 2 | 만료된 SENDING 조회 실행 계획을 확인한 뒤 (status, lease_until) 인덱스 추가를 판단한다. 기존 (status, next_check_at)은 UNKNOWN 조회용이다. |

## 추가 회귀 테스트 제안

아래 항목은 위 30개 통과 결과에 포함되지 않는다.

| 테스트 클래스 | 추가할 검증 |
|---|---|
| PaymentAttemptTest | `rejectsMissingExtTxId`, `rejectsBlankExtTxId`, `rejectsTooLongExtTxId`, `unknownRequiresNextCheckAt`, `unknownCanBecomeRejected` |
| PaymentLegTest 신규 | `approvedCannotBecomeFailed`, `failedCannotBecomeApproved`, `cannotReplaceActiveAttempt`, `rejectsZeroAmount` |
| PaymentEntryTest 신규 | `derivesSourceRefFromSuccessfulAttempt`, `rejectsUnsuccessfulAttempt`, `rejectsUnsavedAttempt` |
| PaymentTest | `rejectsMismatchedSourceRef` |

잘못된 전이를 거부하는 테스트에서는 예외와 함께 기존 상태가 유지되는지도 단언한다. 변경 후 전체 테스트를 다시 실행해 스키마 매핑과 기존 승인 흐름의 회귀를 확인한다.

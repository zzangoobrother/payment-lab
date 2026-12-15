# Phase 1 Task 5 코드 리뷰 — 결제 애플리케이션 서비스

2026-12-16 · 검토 범위 `1120246..ed8647b` · 구현 `0de0486` · 테스트 보강 `ed8647b`

**Task 6 전에 아래 P1 한 건과 P2 두 건을 구현한다.** P3는 동일 수단의 복수 Leg를 허용할 때 다시 검토한다. [Task 5 계약](../plans/2026-12-14-phase1-payment-core.md#task-5-결제-애플리케이션-서비스)을 기준으로 한다.

리뷰 시점에 `PayloadHasherTest`와 `PaymentServiceIntegrationTest`가 통과했다. 주문 잠금 후 멱등 조회, 제약 이름별 충돌 처리, Payment → Leg → Attempt 잠금 순서, 중복 반영 방지, 원장 저장 실패 시 TX2 롤백, 단일 JOIN 조회는 유지한다.

## Claude Code 구현 체크리스트

### 1. P1 · 상위 트랜잭션에서 결제 진입 차단

[PaymentService.pay](../../../src/main/java/com/paymentlab/payment/application/PaymentService.java#L32)에 트랜잭션 선언이 없어도 호출자의 트랜잭션은 유지된다. 이때 기본 전파 방식인 REQUIRED로 동작하는 TX1과 TX2가 상위 트랜잭션에 참여한다. SENDING 커밋 전에 결제사를 호출하고, 외부 승인 후 상위 트랜잭션이 롤백되면 승인 추적에 필요한 기록까지 사라질 수 있다.

- [x] Spring 빈으로 주입받은 `PaymentService`를 `TransactionTemplate.executeWithoutResult` 안에서 호출하는 통합 테스트를 먼저 추가한다. 주문은 미리 생성하고 유효한 요청을 사용한다. `IllegalTransactionStateException`이 발생하고 결제 행과 결제사 승인 호출이 모두 0건인지 확인한다.
- [x] `pay()`에 `@Transactional(propagation = Propagation.NEVER)`를 적용한다. 상위 트랜잭션을 허용해야 한다는 요구가 생기면 `NOT_SUPPORTED`를 별도로 검토한다.
- [x] 기존 `gatewayIsCalledOutsideTransaction`도 유지해 정상 호출에서 활성 트랜잭션이 없음을 확인한다.

### 2. P2 · Clock 주입과 상태 변경 시각 통일

[Task 2에서 이월한 항목](2026-12-14-phase1-task2-review.md#L64)이다. 현재 [PaymentCompletion](../../../src/main/java/com/paymentlab/payment/application/PaymentCompletion.java#L73)과 [PaymentAttempt.touch](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L152)가 각각 현재 시각을 읽어 같은 결과를 반영해도 갱신 시각이 달라질 수 있다.

- [x] `Clock.systemUTC()` 빈을 등록하고 [PaymentPreparation](../../../src/main/java/com/paymentlab/payment/application/PaymentPreparation.java#L74)과 `PaymentCompletion`에 생성자로 주입한다. TX1과 TX2에서 각각 `clock.instant()`를 한 번 읽는다. 결제사 호출 전후의 시각은 서로 구분한다.
- [x] `PaymentAttempt.markSucceeded`, `markRejected`, `markUnknown`에 `Instant now`를 전달해 `updatedAt`을 갱신한다. `@PreUpdate`와 `touch()`를 제거하고 모든 호출부와 도메인 테스트를 갱신한다. 기존 상태 전이 검증과 스케줄 정리 규칙은 유지한다.
- [x] TX2에서 Payment와 Attempt의 갱신 시각, 승인 시 PaymentEntry의 생성 시각이 같은지 저장 후 확인한다. 테스트에서는 TX1과 TX2에 서로 다른 고정 시각을 사용해 갱신 누락도 잡는다.

### 3. P2 · UNKNOWN 최초 재조회 간격 검증

[unknownWhenGatewayResponseTimesOut](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L239)는 `next_check_at`이 NULL이 아닌지만 검사한다. 5분으로 잘못 변경해도 통과한다.

- [x] 테스트용 Clock으로 TX2 시각을 고정하고 커밋된 Attempt의 `next_check_at`을 읽어 `tx2Now.plusSeconds(5)`와 비교한다. 기대값에 운영 코드의 `FIRST_CHECK_DELAY`를 재사용하지 않는다. DB 정밀도 차이를 피하도록 초 단위 고정 시각을 사용한다.
- [x] 실제 Mock 승인 1건, Payment와 Attempt의 UNKNOWN 상태, 원장 0건 검증은 유지한다. 시간 검증을 위해 추가로 대기할 필요는 없다.

## P3 · 복합 결제 단계로 이월

[PayloadHasher](../../../src/main/java/com/paymentlab/shared/idempotency/PayloadHasher.java#L24)는 수단 이름으로만 정렬한다. `CARD:30000,CARD:50000`의 순서를 뒤집으면 해시가 달라진다. Phase 1은 CARD 한 건만 허용하므로 이번에는 해시 규칙을 유지한다. 향후 동일 수단의 복수 Leg를 허용하고 순서가 의미 없다면 금액을 보조 정렬 기준으로 추가하고 순서 반전 테스트를 작성한다.

## 완료 확인

```sh
./gradlew :test --tests '*PayloadHasherTest' --tests '*PaymentServiceIntegrationTest'
./gradlew test
```

수정 후 위 명령으로 대상 테스트와 전체 회귀 테스트를 실행한다. 검증한 항목만 체크하고 실행 결과와 남은 사항을 이 문서 하단에 기록한다.

## 반영 결과

2026-12-16 커밋 `3c09488`에서 P1 1건과 P2 2건을 반영했다. P3는 동일 수단 복수 Leg를 허용하는 단계로 이월한다.

- 회귀 테스트를 먼저 작성해 구현 전 3건이 실패하는 것을 확인했다. Clock 빈만 추가한 상태였다.
  - `payInsideCallerTransactionIsRejected`: 예외가 발생하지 않았다.
  - `completionUsesSingleTimestampForAllChanges`: 기대값 `01:00:07Z`, 실제는 실행 시각이었다.
  - `unknownWhenGatewayResponseTimesOut`: 기대값 `01:00:12Z`, 실제는 실행 시각 + 5초였다.
  - 도메인 테스트는 시그니처 변경 때문에 컴파일 단계에서 실패했다.
- **P1**: `PaymentService.pay()`에 `@Transactional(propagation = Propagation.NEVER)`를 적용했다. `TransactionTemplate` 안에서 호출하면 `IllegalTransactionStateException`이 발생하고, 결제 행과 Mock 승인 호출은 모두 0건이다. `gatewayIsCalledOutsideTransaction`은 그대로 유지했다.
- **P2 Clock**: `shared/ClockConfig`에 `Clock.systemUTC()` 빈을 등록했다.
  - `PaymentPreparation`과 `PaymentCompletion`은 Clock을 생성자로 주입받고, 트랜잭션마다 `clock.instant()`를 한 번만 읽는다.
  - `PaymentAttempt`의 `markSucceeded(extTxId, now)`, `markRejected(now)`, `markUnknown(now, nextCheckAt)`가 `updatedAt`을 갱신한다. `@PreUpdate`와 `touch()`는 제거했다.
  - 거부된 전이에서는 시각이 바뀌지 않는다. 운영 코드에 `Instant.now()` 직접 호출은 남아 있지 않다.
  - 통합 테스트는 TX1을 `01:00:00Z`, TX2를 `01:00:07Z`로 고정한다. DB에서 Payment·Attempt의 `updated_at`과 Entry의 `created_at`이 TX2 시각이고, Payment의 `created_at`이 TX1 시각인지 확인한다.
- **P2 next_check_at**: TX2 시각을 고정하고, 커밋된 `next_check_at`이 `TX2_NOW.plusSeconds(5)`와 같은지 확인한다. 기대값에는 운영 상수 `FIRST_CHECK_DELAY`를 쓰지 않았다. Mock 승인 1건, UNKNOWN 상태, 원장 0건 검증은 유지했다.
- 범위를 좁힌 재리뷰에서 3건 모두 반영됐고 새 결함은 없었다. `./gradlew test --rerun-tasks` 결과 96/96이 통과했다(루트 86, mock-gateway 10).

같은 Task 5에서 내부 리뷰를 받아 `ed8647b`에서도 테스트를 보강했다.
- 멱등 충돌 재조회의 양성 경로 테스트 3건을 추가했다.
- 활성 Attempt 불일치 시 TX2가 롤백되는지 확인하는 테스트를 추가했다.

### 남은 사항

- **P3**: `PayloadHasher`의 보조 정렬 기준과 순서 반전 테스트는 복합 결제 단계에서 다룬다.
- **Clock 테스트 고정 방식**: 테스트는 `@MockitoSpyBean Clock`으로 `instant()`가 TX1, TX2 순서로 값을 돌려주게 고정한다. 앞으로 다른 빈이 같은 Clock을 읽으면 순서가 밀린다. 그때는 고정 방식을 바꾼다.
- **`markUnknown` 인자 순서**: `markUnknown(now, nextCheckAt)`은 두 인자가 모두 `Instant`라서 순서를 바꿔 넘겨도 컴파일된다. 현재 호출부는 올바르다.
- **Task 4에서 이월한 항목**: 헤더 수신 뒤 본문이 멈추면 read timeout이 동작하지 않을 수 있다. 결제사 호출 전체 시간 상한과 본문 크기 상한도 아직 없다. Task 5 범위에 포함하지 않았으므로 Phase 2 복구 작업 전에 어댑터에서 처리한다.

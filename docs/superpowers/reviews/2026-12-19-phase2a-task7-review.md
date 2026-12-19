# Phase 2a Task 7 코드 리뷰 — 복구 작업자

2026-12-19 · 검토 범위 `0a86d9d..88ea3d1` · High 0건, Medium 3건, Low 2건

**조건부 통과.** Task 8 전에 M-1과 M-2를 우선 반영하고 M-3의 알림 기준을 확정한다. M-1과 M-2는 현재 스케줄러와 선점 서비스가 정상적으로 호출할 때는 드러나지 않는 방어 검증의 빈틈이다.

## Claude Code 작업 요청

[Task 7 계획](../plans/2026-12-18-phase2a-recovery.md#L369)과 [설계 §5.4](../specs/2026-12-18-phase2a-recovery-design.md#L181)를 현재 코드와 대조한다. 각 지적을 독립적으로 검토하고 타당한 항목은 회귀 테스트를 먼저 작성한 뒤 구현한다. 정책이 달라지면 설계와 계획에도 반영한다. 이번 범위는 Task 7 리뷰 반영까지다.

다음 동작을 유지한다.

- 한 건씩 선점하고 flush 이후 version을 반환한다. 선점 커밋 뒤 DB 잠금 없이 결제사에 조회한다.
- 반영 시 Payment → Leg → Attempt → recovery_task 순서로 잠근다. 재선점과 늦은 TX2로 무효화된 결과는 폐기한다. 같은 owner의 재선점도 version으로 구별한다.
- 금액 불일치와 LEGACY 계약의 NotFoundFinal은 UNKNOWN을 유지한다. 재예약 시 Attempt와 작업의 다음 조회 시각을 일치시킨다.
- 장기 미확정 알림은 선점 커밋 후 한 번만 남긴다. 반영 트랜잭션이 반복 롤백되는 기존 테스트도 유지한다.

## M-1. 상위 트랜잭션에서 작업자 실행을 차단한다

[RecoveryWorker.runOnce](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L34) · [RecoveryClaimer.claimNext](../../../src/main/java/com/paymentlab/recovery/application/RecoveryClaimer.java#L43) · [RecoveryApplier.apply](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L60)

호출자에 활성 트랜잭션이 있으면 기본 전파 방식인 REQUIRED로 선점과 반영이 모두 합류한다. 선점 잠금을 보유한 채 HTTP를 호출하고 커밋 전에 알림을 출력할 수 있다. 한 작업의 실패가 같은 실행에서 처리한 다른 작업까지 롤백시킬 수도 있다.

- [x] Spring이 주입한 작업자 빈을 사용한다. 기한이 된 작업을 미리 커밋하고 TransactionTemplate 안에서 runOnce를 호출하면 IllegalTransactionStateException이 발생하는지 검증한다. 트랜잭션 종료 후 작업 version과 lease가 그대로이고 조회가 0회인지 확인한다.
- [x] runOnce에 `@Transactional(propagation = Propagation.NEVER)`를 적용해 선점 전 진입을 차단한다.
- [x] 정상 runOnce 경로에서 gateway.inquire 호출 시점의 `TransactionSynchronizationManager.isActualTransactionActive()` 값을 기록한다. 실제 호출 횟수와 모든 호출에서 false였음을 테스트 본문에서 단언한다.

## M-2. 잠근 작업과 결과를 반영할 Attempt의 소속을 확인한다

[RecoveryApplier.discardReason](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L118) · [ClaimedTask](../../../src/main/java/com/paymentlab/recovery/application/ClaimedTask.java)

taskId와 attemptId가 독립적으로 전달된다. 작업 A의 ID·version·owner에 결제 B의 Attempt와 조회 요청이 섞이면 기존 검사만으로는 B에 결과를 반영하면서 A의 작업을 완료할 수 있다. 외래 키는 A의 작업이 참조하는 Attempt의 존재만 보장한다.

- [x] 서로 다른 결제 두 건을 같은 금액으로 준비한다. A의 유효한 선점 정보와 B의 Attempt·조회 요청을 조합해 Approved를 반영한다. 금액 검사나 owner 검사 때문에 테스트가 우연히 통과하지 않게 한다.
- [x] discardReason에서 `task.attemptId() != attempt.id()`이면 공용 applier 호출 전에 결과를 폐기한다. 예외로 롤백시키지 않고 기존 불일치 처리 방식을 따른다.
- [x] 추가 방어로 claimed.request의 provider, merchantRequestId, requestedAt이 잠근 Attempt의 provider, merchantRequestId, createdAt과 일치하는지 검토한다. 적용한다면 taskId와 attemptId가 정상이고 요청 필드만 다른 테스트를 추가한다.
- [x] 두 결제의 Payment·Leg·Attempt 상태, 원장, 작업 version·lease·retry_count·next_run_at·last_outcome이 선점 직후와 동일한지 확인한다.

## M-3. 금액 불일치 WARN의 최초 발생 기준을 명확히 한다

[금액 불일치 설계](../specs/2026-12-18-phase2a-recovery-design.md#L118) · [RecoveryApplier.amountMismatch](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L143) · [RecoveryTask.reschedule](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L130)

현재는 직전 lastOutcome만 비교한다. 불일치가 연속되면 한 번만 경고하지만, AMOUNT_MISMATCH → INQUIRY_FAILED → AMOUNT_MISMATCH 순서에서는 두 번 경고한다. 기존 테스트는 연속 불일치만 다룬다.

| 정책 | 위 시나리오의 WARN | 구현 기준 |
|---|---:|---|
| A. 작업 생애 최초 1회 (권장) | 1회 | 별도 영속 필드로 최초 기록 여부를 보존한다 |
| B. 불일치 상태 재진입마다 1회 | 2회 | 기존 lastOutcome 비교를 유지하고 재진입 정책을 명시한다 |

- [x] 설계의 ‘처음’이 가리키는 범위를 검토해 선택한 정책과 근거를 기록한다. A안은 새 DB 마이그레이션이 필요하며 아직 확정된 요구사항은 아니다.
- [x] A안이면 새 Flyway 마이그레이션으로 nullable `amount_mismatch_alerted_at` 등을 추가한다. 기존 행 처리 기준을 명시하고 장기 미확정용 alerted_at은 독립적으로 유지한다. 최초 기록은 반영 트랜잭션에 포함하고 WARN은 커밋 후 출력한다. 롤백 시 기록과 WARN이 남지 않고 다음 성공 시 경고하는지 확인한다.
- [x] 실제 재예약 시각에 맞춰 테스트 시계를 이동하고 위 세 결과를 차례로 반영한다. 정책별 WARN 횟수와 마지막 사유를 확인한다. 연속 불일치 WARN은 한 번이며 로그에는 paymentId와 attemptId만 남긴다. 금액·외부 거래 ID·거절 코드는 노출하지 않는다.

## L-1. 두 작업자의 조회 구간이 실제로 겹치는지 검증한다

[RecoveryWorkerTest.concurrentWorkersResolveEachTaskOnce](../../../src/test/java/com/paymentlab/recovery/application/RecoveryWorkerTest.java#L426)

시작 신호와 합계만으로는 A가 10건을 모두 끝낸 뒤 B가 0건을 처리해도 통과한다.

- [x] A가 첫 조회에 진입하면 래치로 멈추고 B를 실행한다. A를 풀기 전에 B가 다른 merchantRequestId로 조회에 진입한 사실을 확인한다. 첫 조회만 정지시키고 실제 결제사 조회는 계속 수행한다.
- [x] 모든 대기는 10초로 제한하고 래치 대기 성공 여부를 확인한다. finally에서 대기를 해제하고 실행기를 종료한다.
- [x] 두 작업자가 각각 1건 이상 처리하고 요청 ID별 조회가 1회인지 검증한다. 전체 조회·원장·DONE·PAID 각 10건 단언을 유지한다.

## L-2. lease가 조회 시간에 비해 짧은 설정을 알린다

[RecoveryProperties](../../../src/main/java/com/paymentlab/recovery/application/RecoveryProperties.java#L24) · [GatewayProperties](../../../src/main/java/com/paymentlab/gateway/adapter/GatewayProperties.java#L37) · [lease 산정 원칙](../specs/2026-12-18-phase2a-recovery-design.md#L202)

lease가 1초인데 연결 제한이 2초, 읽기 제한이 5초라면 조회 중 재선점이 반복돼 결과 반영이 지연될 수 있다. version 검사는 오래된 결과를 폐기하지만 중복 조회 자체를 막지는 않는다.

- [x] 각 결제사의 connectTimeout + readTimeout을 계산하고 그중 최댓값과 taskLease를 비교한다. lease가 최댓값 이하이면 기동 시 WARN을 권장한다. 별도 근거 없이 고정 여유 시간이나 기동 실패 조건을 추가하지 않는다.
- [x] 운영 설정에는 결과 반영 트랜잭션과 실행 지연을 위한 여유도 포함하도록 문서화한다. 경고를 구현하면 기본값, 경계값, 여러 결제사 중 한 곳만 초과하는 설정을 검증한다.

## 검증 및 완료 보고

리뷰 시점에 첫 명령으로 복구 테스트 47개가 모두 통과했다. 전체 테스트와 위 신규 회귀 사례는 리뷰 당시 실행하지 않았다.

```bash
./gradlew --offline :test --tests '*recovery.*' --rerun-tasks
./gradlew --offline test --rerun-tasks
```

수정 후 두 명령을 실행하고 이 문서에 항목별 반영 결과, 미반영 사유, M-3 정책과 마이그레이션 여부, 실제 테스트 결과를 기록한다. 실행하지 못한 검증과 남은 위험은 별도로 표시한다.

## 반영 결과

2026-12-19 · 반영 커밋 `954ace7`(구현자)와 후속 커밋(컨트롤러: 재리뷰 Minor 정리, 설계·계획 갱신, 이 기록) · 다섯 항목 모두 반영, 미반영 없음

### 독립 검토

- **M-1 사실 확인.** `RecoveryWorker.runOnce`에 트랜잭션 선언이 없었다. 호출자에게 트랜잭션이 있으면 `claimNext`와 `apply`가 기본 전파(REQUIRED)로 합류해, 선점 잠금을 쥔 채 결제사를 호출할 수 있었다.
- **M-2 사실 확인.** `discardReason`은 작업 상태·version·owner·Attempt 상태·소속은 검사했지만, 잠근 작업의 `attempt_id`가 반영할 Attempt와 같은지는 검사하지 않았다.
- **M-3.** 현재 구현은 직전 `last_outcome`만 비교하므로, 불일치 상태로 재진입하면 다시 경고한다. 리뷰 설명과 같다.

### 항목별 반영

| 항목 | 반영 내용 |
|---|---|
| M-1 | `runOnce`에 `@Transactional(propagation = NEVER)`를 붙였다. `claimNext`와 `apply`는 지금처럼 각자 짧은 트랜잭션을 열고 따로 커밋한다. 호출 경로는 스케줄러와 테스트의 주입 빈(프록시)뿐이고 자기 호출은 없다(재리뷰 확인). 테스트 `runOnceInsideCallerTransactionIsRejectedWithoutSideEffects`: 기한이 된 작업을 커밋한 뒤 `TransactionTemplate` 안에서 호출하면 `IllegalTransactionStateException`이 나고, 작업 version·lease와 조회 0회가 그대로다. `gatewayInquireRunsOutsideAnyTransaction`: 정상 경로의 조회 2회 모두 `isActualTransactionActive() == false` |
| M-2 | `discardReason`에 두 검사를 넣고, 공용 applier를 부르기 전에 폐기한다(예외 아님). `TASK_ATTEMPT_MISMATCH`는 `task.attemptId() != attempt.id()`일 때다. `REQUEST_MISMATCH`는 조회 요청의 provider·merchantRequestId·requestedAt이 잠근 Attempt의 provider·merchantRequestId·created_at과 다를 때다. 두 사유는 정상 경로에서 생길 수 없으므로 INFO가 아니라 WARN으로 남긴다(재리뷰 범위 밖 제안 반영). 테스트 `claimOfOneTaskCannotResolveAnotherAttempt`: 같은 금액의 두 결제에서 A의 정상 선점 정보에 B의 Attempt와 요청을 섞고 B 금액의 Approved를 반영한다. `requestNotMatchingLockedAttemptIsDiscarded`: ID는 맞고 merchantRequestId만 다르다. 둘 다 두 결제의 Payment·Leg·Attempt 상태, 원장, 작업 행 전체가 선점 직후와 같은지 단언한다. 정상 선점에서 requestedAt과 created_at이 어긋날 위험도 점검했다. 둘 다 같은 DATETIME(6) 컬럼을 같은 설정으로 읽고, 생성 시 μs로 절삭하므로 어긋날 수 없다(재리뷰 확인) |
| M-3 | **정책 B(불일치 상태 재진입마다 1회)를 택했다.** 근거는 셋이다. 설계 문구 "AMOUNT_MISMATCH로 처음 바뀔 때"는 상태 전이를 기준으로 쓴 것이다. 다른 결과를 거쳐 다시 불일치가 되면 그사이 결제사가 다른 답을 준 것이므로 새 정보다. 오래 지속되는 불일치는 30분 장기 미확정 알림이 따로 알린다. A안은 확정되지 않은 요구사항 때문에 V4 마이그레이션을 추가해야 해서 택하지 않았고, **마이그레이션은 없다.** 경고 위치의 주석, 설계 §5.2, 계획 Task 7에 정책을 적었다. 테스트 `amountMismatchWarnsOncePerReentry`: 매번 DB의 `next_run_at`으로 시계를 옮기고 불일치 → 조회 실패 → 불일치 → 불일치 순서로 반영한다. WARN은 2회, `retry_count` 4, 마지막 사유는 `AMOUNT_MISMATCH`이고, 로그에 금액과 extTxId가 없다 |
| L-1 | `concurrentWorkersResolveEachTaskOnce`를 고쳤다. A의 첫 조회를 래치로 멈추고, A를 풀기 전에 B가 다른 merchantRequestId로 조회에 들어갔는지 확인한다. 모든 대기는 10초로 제한하고 결과를 단언하며, finally에서 래치를 풀고 실행기를 종료한다. 두 작업자가 각각 1건 이상 처리했는지, 요청 ID별 조회가 1회인지, 전체 조회·원장·DONE·PAID가 각 10건인지 확인한다. 재리뷰 Minor 하나를 반영해, 진입 시점의 요청 ID 수를 `== 2`가 아니라 `>= 2`(중복 없음)로 단언한다. B는 진입 신호 뒤에도 계속 진행하므로 정확히 2를 기대하면 드물게 실패할 수 있다 |
| L-2 | `RecoveryLeaseCheck`를 추가했다. 결제사별 connect + read timeout의 최댓값이 `task-lease` 이상이면 기동 시 WARN을 한 번 남긴다(provider 이름과 시간 값만). 기동 실패나 고정 여유 시간은 넣지 않았다. `enabled`와 무관하게 등록된다. 단위 테스트 4건: 기본 설정(경고 없음), 같은 값(경고), 1ms 초과(경고 없음), 여러 결제사 중 한 곳만 초과(그 결제사 이름으로 경고). lease에 반영 트랜잭션과 실행 지연 여유를 넣어야 한다는 원칙은 설계 §5.4에 적었다 |

함께 반영한 Task 7 내부 리뷰 Minor:
- 작업별 예외 메시지(`boom-sentinel`)가 출력에 없는지 단언한다.
- `claimNext`가 예외를 던지면 실행을 끝내고 0을 반환하며 조회가 0회인지 확인한다(`claimFailureEndsRunWithoutInquiry`).
- Pending 재예약 값을 단언한다: `retry_count` 1, `next_run_at` = now + 15초, Attempt `next_check_at`과 같음.
- 반영이 계속 롤백되거나 버려지는 PENDING 작업이 5분이 아니라 lease 주기로 다시 조회되는 한계를 설계 §5.4에 적었다.
- 재리뷰 Minor: `RecoveryWorker`의 클래스 주석을 NEVER 선언에 맞게 고쳤다.

### 검증 결과

| 확인 | 결과 |
|---|---|
| 수정 전 실패 (구현자) | M-1 두 테스트와 M-2 두 테스트가 수정 전에 실패. L-2는 클래스가 없어 컴파일 실패. M-3·L-1·Minor 테스트는 기존 코드에서도 통과(정책 B 유지, 테스트 보강) |
| 변이 (구현자) | `NEVER` 제거, `TASK_ATTEMPT_MISMATCH` 제거, `REQUEST_MISMATCH` 제거 각각 해당 테스트만 실패, 복원 |
| 변이 (컨트롤러 재현) | `TASK_ATTEMPT_MISMATCH` 검사만 제거하자 `RecoveryWorkerTest` 29개 중 `claimOfOneTaskCannotResolveAnotherAttempt`만 실패, 복원 |
| `./gradlew --offline :test --tests '*recovery.*' --rerun-tasks` | 구현자 3회 연속 통과. 컨트롤러가 최종 변경 뒤 다시 실행해 통과(복구 테스트 57개) |
| `./gradlew --offline test --rerun-tasks` (최종 변경 포함, 컨트롤러 실행) | **292/292 통과** (앱 239, Mock 53), 실패·건너뜀 0 |
| `git diff --check` | 깨끗함 |
| 범위로 한정한 재리뷰 | 다섯 항목 모두 해결, 새 Critical·Important 없음 |

### 남은 사항

- 원장 유일 제약 위반 때 Hibernate `SqlExceptionHelper` 로그에 `Duplicate entry 'A:<extTxId>'`가 남는다. 이번 리뷰 범위 밖이고 Phase 1 TX2에도 있는 문제다. 처리 시점은 사용자 결정을 기다린다(Task 8 또는 최종 리뷰).
- `RecoveryLeaseCheck`는 lease를 넘는 결제사가 여럿이어도 가장 느린 한 곳만 로그에 남긴다. 경고 목적에는 충분하다.

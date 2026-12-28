# Phase 2a Task 5 코드 리뷰 — TX1·TX2 복구 작업 연결과 결과 반영 공용화

2026-12-18 · 검토 커밋 `d98e317`, `cf76cad`, `602b319` · High 0건, Medium 3건, Low 4건

**조건부 통과.** 현재 결제 경로에서 핵심 정합성 결함은 발견하지 못했다. Task 7에서 작업자가 결과 반영 로직을 재사용하기 전에 호출 조건을 강화하고, TX2가 기존 선점을 해제할 때의 중복 조회 정책을 문서에 반영한다.

## Claude Code 작업 요청

[Task 5 계획](../plans/2026-12-18-phase2a-recovery.md#L266)과 [설계 §5.3~5.4](../specs/2026-12-18-phase2a-recovery-design.md)를 현재 코드와 대조한다. 아래 지적 중 타당한 항목을 **Task 5 코드, 테스트, 설계 문서와 구현 계획**에 반영한다. Task 7 경합 시나리오는 계획에 기록하고 Task 6·7 구현은 이번 범위에서 제외한다. 항목별 변경 내용과 미반영 사유, 실제 실행한 검증 결과를 보고한다.

다음 동작은 유지한다.

- TX1에서 SENDING Attempt와 PENDING 작업을 함께 저장한다. 실제 멱등 키 충돌 시 둘 다 롤백되며 추가 승인 호출이 없어야 한다.
- TX2에서 승인·거절은 DONE으로, 미확정은 PENDING으로 처리한다. 미확정 시 Attempt.next_check_at과 작업 next_run_at은 모두 TX2 시각 + 5초이며 retry_count를 유지한다.
- [RecoveryTaskService](../../../src/main/java/com/paymentlab/recovery/application/RecoveryTaskService.java)의 MANDATORY 전파, Payment → Leg → Attempt → recovery_task 잠금 순서, 트랜잭션 밖 결제사 호출을 유지한다.
- 승인과 미확정 처리 후 외부 트랜잭션을 롤백하는 테스트, 앱과 Mock DB에 저장된 요청 시각을 마이크로초 단위로 비교하는 테스트를 보존한다.

## M-1. 공용 결과 반영에 기존 트랜잭션이 필요하다는 조건을 강제한다

[AttemptResultApplier.java L17–32](../../../src/main/java/com/paymentlab/payment/application/AttemptResultApplier.java#L17)

현재 PaymentCompletion은 트랜잭션 안에서 호출한다. 향후 다른 호출자가 트랜잭션 없이 approve를 실행하면 원장 저장소의 saveAndFlush가 자체 트랜잭션으로 커밋된 후 Leg 또는 Payment 상태 전이가 실패할 수 있다. 이 경우 원장만 남을 위험이 있다.

- 클래스에 `@Transactional(propagation = Propagation.MANDATORY)`를 적용하는 방안을 권장한다. 호출자 트랜잭션에 참여하고, 트랜잭션이 없으면 상태 변경 전에 거부한다.
- [공용 반영 통합 테스트](../../../src/test/java/com/paymentlab/payment/application/AttemptResultApplierIntegrationTest.java)에서 Spring이 주입한 빈으로 approve, decline, notSent, unresolved를 각각 트랜잭션 밖에서 호출한다. 테스트 자체에 트랜잭션이 걸리지 않도록 한다.
- 트랜잭션 부재 예외와 원장 0건, 기존 엔티티 상태 보존을 확인한다. 정상 호출 및 외부 롤백 테스트도 통과해야 한다.

## M-2. 실패·미확정 경로에서도 엔티티 소속과 활성 Attempt를 검증한다

[PaymentCompletion.java L50–78](../../../src/main/java/com/paymentlab/payment/application/PaymentCompletion.java#L50) · [AttemptResultApplier.java L35–58](../../../src/main/java/com/paymentlab/payment/application/AttemptResultApplier.java#L35)

현재 TX2는 호출 전에 소속과 활성 Attempt를 확인한다. 공용 메서드 자체는 서로 다른 결제의 엔티티를 받아도 decline, notSent, unresolved에서 이를 거부하지 않는다. 예를 들어 결제 A와 Leg A에 Attempt B를 넘기면 A의 결제와 Leg가 FAILED로 바뀌고 B의 Attempt가 REJECTED가 될 수 있다.

- 모든 반영 경로에서 최초 변경 전에 Payment.id와 Leg.paymentId, Leg.id와 Attempt.legId, Leg.activeAttemptId와 Attempt.id의 일치를 검증한다. 기존 검증을 공용화할 때 TX2의 늦은 응답 무시 순서와 오류 로그 정책을 보존한다.
- 잠금 획득과 TX2의 SENDING 검사, 작업자의 version·lease_owner 검사는 각 호출자가 담당한다.
- 다른 결제의 Attempt로 decline, 비활성 Attempt로 notSent, 다른 Leg로 unresolved를 호출하는 테스트를 추가한다. 예외 직후 전달한 객체도 검사해 롤백에 가려진 선행 변경이 없는지 확인한다.

## M-3. TX2 Unknown의 lease 해제 정책을 설계와 테스트에 반영한다

[RecoveryTask.scheduleAfterUnknown](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L136) · [설계 목표](../specs/2026-12-18-phase2a-recovery-design.md#L27) · [중복 조회 보장 범위](../specs/2026-12-18-phase2a-recovery-design.md#L201)

구현은 TX2 Unknown이 기존 lease를 해제해 새 예약 시각부터 다시 선점할 수 있게 한다. 이 동작은 타당하다. 설계는 lease 만료 후 재선점한 경우에만 중복 조회를 허용하고, [Task 5 결정 사항](../plans/2026-12-18-phase2a-recovery.md#L318)은 해제를 후보안으로 남겨 두고 있다.

**이번에 반영할 내용**은 기존 lease의 자연 만료와 TX2 Unknown의 명시적 선점 해제 두 경우에 중복 조회가 가능하다고 문서를 갱신하는 것이다. 기존 선점의 권한이 유지되는 동안에는 재선점을 막고, 중복 조회가 발생해도 확정 결과는 최대 한 번 반영한다.

**[Task 7 계획](../plans/2026-12-18-phase2a-recovery.md#L369)에 추가할 테스트**는 `lateUnknownInvalidatesClaimAndAllowsEarlyReclaim`이다. 실제 JPA 커밋과 제어 가능한 테스트 시계를 사용한다.

| TX1 이후 | 동작과 확인 사항 |
|---|---|
| 10초 | A가 40초까지 선점하고 커밋된 version을 보관한다. 조회 결과 반영은 대기시킨다. |
| 11초 | 늦은 TX2 Unknown이 커밋된다. version 증가, owner와 lease_until 해제, 두 예약 시각 16초, retry_count 유지 여부를 확인한다. |
| 16초 직전 | 재선점할 수 없다. |
| 16초 | B가 기존 만료 예정 시각인 40초보다 먼저 재선점한다. |
| 17초 | B가 APPROVED를 반영해 PAID, DONE, 원장 1건으로 확정한다. |
| 18초 | A의 늦은 미확정 결과를 폐기한다. 결제 상태, 원장, 작업 version, retry_count, next_run_at이 바뀌지 않는다. |

## L-1. 실패 근거 테스트에서 실제 전달 인자를 구분한다

[AttemptResultApplierIntegrationTest](../../../src/test/java/com/paymentlab/payment/application/AttemptResultApplierIntegrationTest.java)의 두 실패 테스트는 최종 상태를 검증한다. Payment와 Leg는 근거가 null인지 검사하므로 두 enum 값을 서로 바꿔도 현재 단언은 통과할 수 있다.

- 단위 테스트에서 decline은 GATEWAY_DECLINED, notSent는 CONFIRMED_NOT_PROCESSED를 Payment와 Leg 양쪽에 전달하는지 확인하거나, 실패한 Attempt 상태로부터 근거를 도출하도록 설계한다.
- 기존 DB 상태 검증과 LEGACY 거부 테스트를 유지한다. 테스트를 위해 별도 근거 컬럼을 추가할 필요는 없다.

## L-2. 작업 행 잠금 쿼리를 한 번으로 줄일 수 있는지 검토한다

[RecoveryTaskService.lockTask](../../../src/main/java/com/paymentlab/recovery/application/RecoveryTaskService.java#L37) · [RecoveryTaskRepository](../../../src/main/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepository.java)

현재 스칼라 ID 조회 후 PK로 비관적 잠금을 획득한다. 유일 조건인 (attempt_id, task_type)에 PESSIMISTIC_WRITE를 직접 적용하면 왕복 한 번을 줄일 수 있다. 현행 방식의 정합성 결함은 발견하지 못했으므로 선택적 최적화로 다룬다.

변경한다면 실제 MySQL에서 작업자 선점과 TX2 잠금 경합을 검증한다. 잠금 순서와 최신 상태 조회를 보존하고, 검증이 어렵거나 잠금 범위가 불리해지면 현재 방식을 유지하고 이유를 기록한다.

## L-3. 멱등 충돌 테스트의 비동기 대기에 상한을 둔다

[PaymentServiceIntegrationTest.java L325–340](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L325)

TX1이 잠금을 보유한 채 별도 연결의 INSERT를 `CompletableFuture.runAsync(...).join()`으로 기다린다. 향후 FK나 잠금 순서 변경으로 두 요청이 서로 기다리면 테스트가 장시간 멈출 수 있다.

- 테스트 전용 Executor와 제한 시간 있는 Future.get 등을 검토한다. 실패 시 TX1이 롤백되고 별도 작업이 종료되도록 정리한다. Future 시간 제한만으로 실행 중인 JDBC 문장이 취소된다고 가정하지 않는다.
- 실제 유일 제약 위반, 충돌 전 TX1 내부 행 가시성, 롤백 후 신규 Payment·Attempt·작업이 남지 않는다는 단언과 외부 승인 호출 수를 유지한다.

## L-4. 중복 조회가 안전한 이유를 정확히 설명한다

[RecoveryTask 주석](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L136)과 설계 §5.4의 읽기 전용 설명을 수정한다. [Mock 조회](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L100)는 기한이 지났고 행이 없으면 NOT_PROCESSED를 저장한다.

조회는 신규 승인을 만들지 않는다. 같은 requestId에 대해 먼저 저장된 판정을 재사용하고 기본키가 중복 행 생성을 막는다. 앱에서는 선점 version과 owner 검사로 이전 작업자의 늦은 반영을 차단한다. 마지막 검사는 Task 7에서 구현할 예정임을 구분한다.

## 검증 기록과 완료 기준

리뷰 당시 `./gradlew --offline test --rerun-tasks`가 55초에 성공했다. 앱 177건과 Mock 53건, 총 230건이 통과했고 실패·오류·제외는 0건이었다. `git diff --check 6018cf7`도 통과했다. Task 4 중간 버전으로 결제를 받은 로컬 DB의 누락 여부는 확인하지 않았다. 해당되는 환경은 [Task 4 리뷰 M-1](2026-12-18-phase2a-task4-review.md)의 점검 절차를 참고한다.

- [x] Task 5 수정 후 `./gradlew :test --tests 'com.paymentlab.payment.application.*' --tests 'com.paymentlab.recovery.*' --rerun-tasks`를 실행한다.
- [x] `./gradlew test`와 `git diff --check`를 실행한다.
- [x] 설계와 계획에 lease 해제 결정 및 Task 7 검증 시나리오가 일치하는지 확인한다.
- [x] M-1\~M-3, L-1\~L-4별 처리 결과와 미반영 사유, 새 테스트 결과, 후속 작업을 구분해 보고한다.

## 반영 결과

2026-12-18 커밋 `b61ed99`(코드·테스트)와 이 문서를 포함한 문서 커밋에서 M-1, M-2, M-3, L-1, L-3, L-4를 반영했다. L-2는 반영하지 않았다(아래 이유). 리뷰의 "유지" 목록은 그대로다: TX1의 Attempt·작업 동시 저장과 충돌 시 함께 롤백, TX2의 DONE/PENDING 처리와 TX2 시각 +5초 일치, `MANDATORY` 전파와 잠금 순서, 트랜잭션 밖 결제사 호출, 외부 롤백 테스트와 마이크로초 비교 테스트.

### 항목별 반영

| 항목 | 반영 |
|---|---|
| M-1 트랜잭션 필수 | `AttemptResultApplier`에 클래스 수준 `@Transactional(propagation = MANDATORY)`를 붙였다. 트랜잭션 밖 호출 테스트 4건(approve/decline/notSent/unresolved)은 테스트 자체에 트랜잭션 없이 Spring 빈을 호출한다. `IllegalTransactionStateException`, 원장 0건, DB 상태와 전달 객체 보존을 확인한다 |
| M-2 소속·활성 검증 | 네 메서드 모두 첫 변경 전에 `Payment.id == Leg.paymentId`, `Leg.id == Attempt.legId`, `Leg.activeAttemptId == Attempt.id`를 검증한다(approve는 `markSucceeded`·`saveAndFlush`보다 앞). 메시지에는 ID만 넣고 상태 검사는 넣지 않았다. `PaymentCompletion`의 검사·로그 순서는 그대로다. 불일치 테스트 4건은 예외 직후 전달한 Java 객체가 그대로인지, 원장 0건인지 확인한다 |
| M-3 lease 해제 정책 | 설계 §2 목표, §5.3, §5.4를 갱신했다: TX2 Unknown은 다음 실행 시각을 설정하고 lease를 해제하며 version을 올린다. 중복 조회는 lease 자연 만료와 TX2 Unknown의 명시적 해제 두 경우에만 허용하고, 선점 권한이 유지되는 동안에는 재선점을 막는다. 구현 계획의 "후보안"을 "확정"으로 바꾸고, Task 7에 `lateUnknownInvalidatesClaimAndAllowsEarlyReclaim`(10s~18s 시나리오)를 추가했다 |
| L-1 근거 전달 | `AttemptResultApplierTest`(Mockito 단위 테스트)가 decline은 `GATEWAY_DECLINED`, notSent는 `CONFIRMED_NOT_PROCESSED`를 `Leg.fail`과 `Payment.markFailed` 양쪽에 넘기는지 확인한다. 근거 컬럼은 추가하지 않았다 |
| L-3 비동기 대기 상한 | 멱등 충돌 테스트가 테스트 전용 `ExecutorService`와 `future.get(10s)`를 쓰고, finally에서 `shutdownNow`·`awaitTermination`을 실행한다. 시간이 초과되면 예외로 TX1이 롤백된다. 실행 중인 JDBC 문장의 취소는 가정하지 않는다. 기존 단언은 유지했다 |
| L-4 중복 조회 안전성 설명 | `RecoveryTask.scheduleAfterUnknown` 주석과 설계 §5.4를 고쳤다. 조회는 새 승인을 만들지 않는다. Mock은 기한이 지난 무기록 요청에 `NOT_PROCESSED`를 저장하지만, 같은 requestId의 먼저 저장된 판정을 재사용하고 기본키가 중복 행을 막는다. 이전 작업자의 늦은 반영은 선점 version·owner 검사로 막으며, 이 검사는 Task 7에서 구현한다 |

### 미반영: L-2 잠금 쿼리 1회화

현재 방식(ID 스칼라 조회 → PK 비관적 잠금)을 유지한다.
- 정합성 결함이 없다. Phase 1 TX2의 "엔티티를 먼저 올리지 않고 ID로 잠근다" 패턴과 같다.
- SKIP LOCKED 테스트와 TX2 경합 테스트가 이 경로로 검증돼 있다.
- 보조 유일 인덱스 `(attempt_id, task_type)`에 직접 `FOR UPDATE`를 걸면 InnoDB가 인덱스 레코드와 PK 레코드를 함께 잠근다. 잠금 범위가 달라지므로 경합 테스트를 다시 검증해야 한다.
- 이득은 왕복 1회다.

### 수정 전 재현 (결함 주입)

- 트랜잭션 밖 호출 4건과 불일치 4건은 구현 전에 행동으로 실패했다.
- decline·notSent의 근거 값을 서로 바꾸면 단위 테스트 2건이 `ArgumentsAreDifferent`로 실패했다.
- notSent의 소속 검증을 지우면 `notSentWithInactiveAttemptIsRejected`가 "Expecting code to raise a throwable"로 실패했다.
- 주입 후 코드는 원복했다.

### 검증

| 확인 | 결과 |
|---|---|
| `./gradlew :test --tests 'com.paymentlab.payment.application.*' --tests 'com.paymentlab.recovery.*' --rerun-tasks` | 통과 |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 240/240 (앱 187, mock-gateway 53), 실패·건너뜀 0 |
| `git diff --check` | 출력 없음 |
| 설계·계획 일치 | lease 해제 결정이 설계 §2·§5.3·§5.4와 계획 Task 5 결정 사항, Task 7 시나리오에 같은 내용으로 반영됐다 |

범위를 좁힌 재리뷰에서 모두 반영됐고 새 결함은 없었다.

### 후속 작업 (Task 7, 구현 계획에 기록)

- `lateUnknownInvalidatesClaimAndAllowsEarlyReclaim`: 늦은 TX2 Unknown이 선점을 무효화하고 예약 시각부터 재선점되는지, 이전 작업자의 늦은 결과가 폐기되는지 확인한다.
- 작업자는 TX2 전용인 `RecoveryTaskService`의 완료·재예약 메서드를 재사용하지 않는다. 잠근 작업의 version·owner를 직접 확인한다.
- applier 예외는 `MANDATORY` 프록시를 지나며 호출자 트랜잭션을 rollback-only로 표시한다. 그래서 작업자는 version·owner·소속·활성 검사를 applier 호출 전에 끝내고, 불일치면 아무것도 쓰지 않는다. TX2는 `PaymentCompletion`이 먼저 검사하므로 영향이 없다.

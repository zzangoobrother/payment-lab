# Phase 2a Task 4 코드 리뷰 — V3 마이그레이션과 복구 도메인

2026-12-18 · 검토 커밋 `eaf867b`, `7e6b4b2` · High 0건, Medium 3건, Low 4건

**조건부 통과.** 기존 데이터 보정과 LEGACY 보호 로직은 설계에 부합한다. Task 5 착수 시 중간 버전에서 생긴 복구 작업 누락 가능성을 확인하고 작업자 구현 전 선점 조건을 보강한다.

## Claude Code 작업 요청

[Task 4 계획](../plans/2026-12-18-phase2a-recovery.md#L213)과 [설계 §5.2~5.4](../specs/2026-12-18-phase2a-recovery-design.md)를 현재 코드와 대조한다. 타당한 지적을 **Task 4 도메인, 테스트, 관련 계획과 배포 문서**에 반영한다. Task 5·7의 실제 구현은 이번 범위에서 제외한다. 이미 적용된 V3는 수정하지 않는다. 완료 후 항목별 반영 내용, 미반영 사유, 후속 결정 사항과 테스트 결과를 보고한다.

다음 동작을 유지한다.

- V3 이전 Attempt는 LEGACY로 보존하고 기존 SENDING·UNKNOWN에만 작업을 생성한다. V2까지 적용한 실제 MySQL DB에 데이터를 넣은 뒤 V3를 검증하는 테스트를 유지한다.
- 신규 Attempt는 WINDOWED를 명시한다. NOT_SENT는 WINDOWED의 SENDING·UNKNOWN에서만 허용하고 LEGACY 거부 시 상태와 일정을 보존한다.
- Attempt 생성 시각과 최초 lease는 동일한 마이크로초 절삭 값을 기준으로 한다. 반복 UNKNOWN 처리 시 Payment의 기존 갱신 시각을 보존한다.
- TX2 Unknown의 예약 시각은 기존보다 늦더라도 Attempt의 next_check_at과 일치시킨다. 재시도 횟수는 유지한다.

## M-1. V3 적용 후 Task 5 연결 전 생성된 미확정 거래가 누락될 수 있다

[V3__recovery.sql L26–31](../../../src/main/resources/db/migration/V3__recovery.sql#L26) · [PaymentPreparation](../../../src/main/java/com/paymentlab/payment/application/PaymentPreparation.java)

V3는 적용 시점의 미확정 거래만 보정한다. Task 4 버전에서 신규 결제를 받아 TX2가 실패하면 SENDING이 남지만 TX1이 복구 작업을 만들지 않는다. 같은 DB로 Task 5 이후 버전을 실행해도 V3는 다시 실행되지 않아 해당 거래가 작업자 조회 대상에서 빠진다. 실제 누락 데이터가 발견된 것은 아니며 중간 버전으로 결제를 받은 경우에 해당한다.

**Task 5 착수 조건**으로 다음 내용을 [구현 계획](../plans/2026-12-18-phase2a-recovery.md#L266)과 [배포 절차](../../../README.md)에 기록한다.

1. Task 4와 Task 5를 같은 배포 단위로 관리하고 TX1의 작업 생성이 연결되기 전에는 결제 유입을 재개하지 않는다.
2. 이미 중간 버전에서 결제를 받은 DB는 아래 읽기 전용 SQL로 누락 여부를 확인한다.
3. 누락이 있으면 기존 계약 버전을 보존하고 누락된 조회 작업만 생성하는 후속 마이그레이션을 Task 5에서 검토한다. 적용 후 누락 0건과 기존 작업의 중복·변경 없음을 검증한다.

```sql
SELECT a.id, a.status, a.gateway_contract
FROM payment_attempt a
LEFT JOIN recovery_task t
  ON t.attempt_id = a.id
 AND t.task_type = 'INQUIRE_AUTHORIZATION'
WHERE a.status IN ('SENDING', 'UNKNOWN')
  AND t.id IS NULL;
```

## M-2. 계획된 작업자 식별자가 lease_owner 길이를 초과할 수 있다

[RecoveryTask](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L45) · [Task 7 계획](../plans/2026-12-18-phase2a-recovery.md#L368)

DB와 엔티티의 lease_owner 상한은 64자다. 계획의 hostname:pid:UUID 형식은 호스트명 26자, PID 5자, UUID 36자와 구분자 2개만으로 69자가 된다. 선점 시 flush가 실패하면 해당 작업자는 복구를 진행할 수 없다.

- Task 7 계획에서 소유자 식별자로 36자 UUID를 사용하는 방안을 권장한다. 호스트명과 PID가 필요하면 별도 진단 정보로 관리한다.
- Task 4의 claim에서 null, 공백, 64자 초과 owner를 상태 변경 전에 거부한다. 64자 허용, 65자 거부, 공백 거부 및 거부 후 필드 보존을 검증한다.

## M-3. claim이 유효한 lease를 덮어쓸 수 있다

[RecoveryTask.claim](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L88) · [RecoveryTaskRepository.claimNextDue](../../../src/main/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepository.java#L24)

정상 조회 경로는 SQL로 선점 대상을 제한하지만 도메인 메서드를 직접 호출하면 미래 작업을 선점하거나 유효한 lease를 덮어쓸 수 있다. claim에서 모든 조건을 확인한 뒤 필드를 변경한다.

| 조건 | 기대 결과 |
|---|---|
| PENDING이고 nextRunAt이 now와 같으며 기존 lease 없음 | 선점 허용 |
| nextRunAt이 now보다 미래이거나 DONE | 거부 |
| 기존 leaseUntil이 now보다 미래이거나 정확히 같음 | 거부 |
| 기존 leaseUntil이 now보다 과거 | 다른 조건 충족 시 재선점 허용 |
| 새 leaseUntil이 now와 같거나 과거 | 거부 |

기존 lease 만료 경계는 SQL의 `lease_until < :now`와 일치시킨다. 거부 시 owner, leaseUntil, updatedAt이 바뀌지 않는지 확인한다. [Repository 테스트](../../../src/test/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepositoryTest.java)의 claimNextDueReclaimsExpiredLease는 정상적으로 미래 만료 시각을 지정해 선점한 뒤 조회 기준 시각을 만료 이후로 이동하도록 수정한다.

## L-1. markAlerted가 완료된 작업과 최초 알림 시각을 변경할 수 있다

[RecoveryTask.markAlerted](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L127)

- DONE에서는 거부하고 이미 alertedAt이 있으면 최초 값과 updatedAt을 유지한다.
- 최초 기록 여부를 boolean으로 반환하면 Task 7에서 커밋 후 경고를 출력할지 판단할 수 있다. 30분 경과 판단은 선점 서비스에 둔다.
- 최초 기록, 반복 호출, DONE에서의 거부를 검증한다.

## L-2. SKIP LOCKED를 독립된 트랜잭션으로 검증한다

[RecoveryTaskRepositoryTest](../../../src/test/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepositoryTest.java)

기존 테스트는 저장된 lease 조건을 확인한다. 다른 트랜잭션이 DB 행 잠금을 보유한 경우도 실제 MySQL에서 확인한다.

1. 실행 가능한 작업 두 건을 만들고 커밋한다. 둘 다 lease가 없어야 한다.
2. TX-A가 첫 번째 작업을 잠근 뒤 커밋 전에 대기한다.
3. 독립된 TX-B에서 claimNextDue가 A의 잠금 해제를 기다리지 않고 두 번째 작업을 반환하는지 확인한다.
4. A가 작업을 변경하지 않고 커밋하면 TX-C에서 다시 첫 번째 작업을 선택할 수 있어야 한다.

Task 7과 동일한 READ_COMMITTED를 사용한다. 래치와 Future에 제한 시간을 두고 실패 시에도 finally에서 대기 해제와 스레드 정리를 보장한다.

## L-3. pullForward 이름을 실제 예약 동작에 맞춘다

[RecoveryTask.pullForward](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L116)

기존 예약이 10초이고 TX2 Unknown이 8초에 발생하면 새 예약은 13초다. 늦은 시각도 그대로 설정하는 후속 커밋의 동작이 타당하다. 이름은 `scheduleAfterUnknown` 또는 `updateNextRunAt`을 검토한다. 변경 시 호출부, 테스트와 Task 5의 관련 인터페이스 명칭도 일치시킨다. 더 이른 시각과 더 늦은 시각 양쪽의 단언을 유지한다.

## L-4. 필수 시각 인자를 변경 전에 검증한다

[RecoveryTask.java L88–130](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L88)

claim, complete, reschedule, pullForward, markAlerted에서 now가 null이면 먼저 거부한다. 예를 들어 complete(null)이 DONE으로 전이하고 lease를 지운 뒤 DB 갱신에 실패하는 일을 막는다. [도메인 테스트](../../../src/test/java/com/paymentlab/recovery/domain/RecoveryTaskTest.java)에 예외 후 상태, 일정, 횟수, 소유자와 기존 시각이 보존되는지 검증을 추가한다.

## Task 5·7 연계 시 결정할 사항

**늦은 TX2 Unknown과 이미 선점된 작업의 경합**을 후속 계획에 기록한다. 10초에 A가 40초까지 선점하고 11초에 TX2가 16초로 재예약하면 작업 버전이 바뀐다. 12초에 도착한 A의 결과는 폐기된다. 기존 lease를 유지하면 예약 시각이 지나도 40초를 초과해야 재선점할 수 있다.

| 정책 | 영향 |
|---|---|
| 기존 lease 유지 | 중복 조회를 억제하지만 재조회가 지연될 수 있다 |
| 버전 무효화와 함께 lease 해제 | 예약 시각부터 다시 조회할 수 있지만 이전 호출과 겹칠 수 있다 |

Task 4에서는 기존 lease 동작을 유지한다. Task 5에서 정책을 결정하고 Task 7에서 재선점 가능 시각과 이전 작업자의 늦은 결과 폐기를 검증한다. 공용 결과 반영 로직에서는 GATEWAY_DECLINED와 REJECTED, CONFIRMED_NOT_PROCESSED와 WINDOWED의 NOT_SENT가 각각 일치하는지도 확인한다. 현재 FailureEvidence 인자 검사는 null 여부만 확인한다.

## 검증 기록과 완료 기준

리뷰 시 `./gradlew --offline test --rerun-tasks`를 실행했다. 앱 155건과 Mock 53건, 총 208건이 52초에 통과했다. 실패·오류·제외는 0건이며 `git diff --check 008c39d`도 통과했다. 아래는 수정 후 다시 확인할 항목이다.

- [x] `./gradlew :test --tests 'com.paymentlab.recovery.*' --tests 'com.paymentlab.payment.domain.*' --rerun-tasks`로 도메인, Repository, 마이그레이션을 검증한다.
- [x] `./gradlew test`와 `git diff --check`를 실행한다.
- [x] M-1\~M-3, L-1\~L-4의 반영 여부와 미반영 사유를 보고한다. 후속 작업에서 결정할 내용과 이번에 실제 검증한 결과를 구분한다.

## 반영 결과

2026-12-18 커밋 `da63455`에서 코드·테스트·README에 해당하는 항목(M-1의 배포 문서, M-2의 Task 4 부분, M-3, L-1~L-4)을 반영했다. Task 5·7에서 처리할 사항은 [구현 계획](../plans/2026-12-18-phase2a-recovery.md)에 기록했다. 이미 적용된 V3는 수정하지 않았다. 미반영 항목은 없다. 리뷰의 "유지" 목록도 그대로다: LEGACY 보존과 SENDING·UNKNOWN만 보정, WINDOWED 명시와 NOT_SENT 제한, 마이크로초 절삭 기준의 생성 시각·최초 lease, 반복 UNKNOWN에서 갱신 시각 보존, TX2 Unknown 예약 시각 일치.

### 이번에 반영한 것 (코드·테스트·문서)

| 항목 | 반영 |
|---|---|
| M-1 중간 버전 누락 | README 배포 절차에 5~7단계를 추가했다. Task 4·5는 같은 배포 단위이고 TX1 작업 생성이 연결되기 전에는 결제를 재개하지 않는다. 중간 버전으로 결제를 받은 DB는 읽기 전용 SQL로 누락을 확인한다. 누락이 있으면 계약 버전을 보존한 후속 마이그레이션을 검토한다 |
| M-2 owner 길이 | `claim`이 owner가 null·공백·64자 초과면 상태 변경 전에 `IllegalArgumentException`을 던진다. `claimRejectsInvalidOwner`: 64자 허용, null·빈 문자열·공백·65자 거부, 거부 후 필드 보존 |
| M-3 claim 가드 | 모든 조건을 필드 대입 전에 검사한다: PENDING, `nextRunAt <= now`, 기존 lease가 null이거나 `< now`(정확히 같으면 거부, SQL `lease_until < :now`와 같은 경계), 새 lease `> now`. 리뷰 표의 다섯 경우를 테스트한다(`claimAllowedWhenDueExactlyNowWithoutLease`, `claimRejectsFutureOrDoneTask`, `claimRejectsLiveOrBoundaryLeaseButAllowsExpired`, `claimRejectsNonFutureLeaseUntil`). `claimNextDueReclaimsExpiredLease`는 미래 lease로 정상 선점한 뒤 조회 기준 시각을 만료 뒤로 옮기도록 바꿨다 |
| L-1 markAlerted | `boolean`을 반환한다. DONE은 거부하고, 이미 기록돼 있으면 최초 값과 `updatedAt`을 유지하며 false를 반환한다(`markAlertedRecordsFirstTimeOnly`, `markAlertedRejectedWhenDone`) |
| L-2 SKIP LOCKED | `claimNextDueSkipsRowLockedByAnotherTransaction`: 실제 MySQL, READ_COMMITTED 독립 트랜잭션으로 검증한다. TX-A가 첫 작업을 잠그고 대기하는 동안 TX-B는 기다리지 않고 두 번째 작업을 받는다. A가 커밋한 뒤 TX-C는 첫 작업을 받는다. 모든 대기에 제한 시간이 있고 finally에서 해제·정리한다. SKIP LOCKED를 빼면 B가 5초 제한에서 실패한다 |
| L-3 이름 | `pullForward`를 `scheduleAfterUnknown`으로 바꿨다. 이른 시각·늦은 시각 단언은 유지했다 |
| L-4 null 시각 | `claim`, `complete`, `reschedule`, `scheduleAfterUnknown`, `markAlerted`가 변경 전에 null을 거부한다. `nullTimesRejectedBeforeAnyChange`는 상태·횟수·lease·일정·시각이 보존되는지 확인한다 |

### 구현 계획에 기록한 것 (Task 5·7)

- **Task 5 착수 조건**: 중간 버전 누락 점검 SQL과, 누락 시 후속 마이그레이션(V4)을 검토하는 절차.
- **Task 5 결정 사항**: 늦은 TX2 Unknown이 이미 선점된 작업을 재예약할 때의 lease 정책. 후보안은 lease 해제이고, 확정하면 `scheduleAfterUnknownKeepsExistingLease`도 바꾼다.
- **Task 5 공용 반영**: `GATEWAY_DECLINED`는 `REJECTED`와, `CONFIRMED_NOT_PROCESSED`는 `WINDOWED` Attempt의 `NOT_SENT`와만 쓰이도록 고정한다.
- **인터페이스 이름**: `scheduleAuthorizationInquiryAfterUnknown`. Attempt `next_check_at`과 작업 `next_run_at`이 같은 값이다.
- **Task 7 작업자 식별자**: UUID 문자열(36자)을 쓴다. `markAlerted`가 true일 때만 알림을 남긴다.
- **Task 7 선점 서비스**: `claimNextDue`와 같은 `now`를 `claim`에 넘긴다.

### 검증

| 확인 | 결과 |
|---|---|
| `./gradlew :test --tests 'com.paymentlab.recovery.*' --tests 'com.paymentlab.payment.domain.*' --rerun-tasks` | 통과 |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 217/217 (앱 164, mock-gateway 53), 실패·건너뜀 0 |
| `git diff --check` | 출력 없음 |

범위를 좁힌 재리뷰는 각 가드를 없앴을 때 새 테스트가 실패하는지를 코드로 따져 봤다. 가드를 없애도 통과하는 Important 수준의 테스트는 없었다.

### 남은 사항

- 수정 전 RED는 기존 `RecoveryTask`로 되돌렸을 때의 컴파일 실패로만 확인했다. 행동 단언이 예전 동작에서 실패하는지는 재리뷰가 코드로 판단했다.
- `claim`의 `now`·`leaseUntil` null 테스트 두 건은 명시적 `requireNonNull`이 없어도, 뒤쪽 비교에서 상태를 바꾸기 전에 NPE가 나서 통과한다. 불변식은 지켜지므로 결함은 아니다.
- SKIP LOCKED 테스트의 finally에서 `awaitTermination` 단언이 실패하면 원래 예외를 가릴 수 있다(Minor).

# Phase 2a 최종 코드 리뷰 — 미확정 결제 복구

2026-12-19 · 검토 기준 `a66b36a` · Task 1~8 및 후속 수정 · High 0건, Medium 2건, Low 2건

**조건부 통과.** 정상 결제와 장애 복구 경로에서 중복 승인이나 원장 중복 반영 결함은 발견하지 못했다. Phase 2a 종료 전에 M-1·M-2를 검증하고 보강한다. L-1·L-2는 운영 한계와 대응 절차를 기록한다.

## Claude Code 작업 요청

[복구 설계](../specs/2026-12-18-phase2a-recovery-design.md), [구현 계획](../plans/2026-12-18-phase2a-recovery.md), [결정 기록](../../spec/decisions.md)과 현재 구현을 대조한다. 아래 위험을 독립적으로 평가하고 회귀 테스트로 확인한 뒤 타당한 변경을 반영한다. 제안한 구현 방식은 선택 사항이다. Phase 2b 운영 API와 Phase 5 지표 구현은 이번 범위에서 제외한다.

다음 보장을 유지한다.

- TX1에서 승인 호출 전에 Attempt와 복구 작업을 함께 커밋한다. 결제사 조회는 트랜잭션 밖에서 실행한다.
- 선점은 한 건씩 수행하고 flush 이후 version을 반환한다. 반영 시 Payment → Leg → Attempt → 작업 순서로 잠그고 소속·활성 시도·요청·version·owner를 검증한다.
- 승인 상태와 원장은 함께 커밋한다. 금액 불일치와 LEGACY의 NOT_FOUND_FINAL은 미확정으로 유지한다. 늦은 결과는 새 선점과 TX2의 변경을 덮어쓰지 않는다.
- 장기 미확정 알림은 선점 커밋 후 한 번만 남긴다. 금액 불일치 WARN은 기존 정책 B에 따라 재진입할 때마다 한 번 남긴다.

## M-1. 오래 걸린 실패 작업이 뒤의 정상 작업을 가로막지 않게 한다

[RecoveryWorker.runOnce와 process](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L43) · [RecoveryTaskRepository.claimNextDue](../../../src/main/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepository.java#L28)

선점 후 반영이 롤백되면 기존 lease와 next_run_at이 남는다. A가 가장 오래된 작업이고 잠금 대기 등으로 처리 시간이 30초 lease를 넘기면, 실패 직후 다음 선점에서 A가 다시 첫 후보가 된다. 실패가 반복되면 같은 실행의 처리 한도를 A가 모두 소비할 수 있다. [기존 설계의 반복 롤백 한계](../specs/2026-12-18-phase2a-recovery-design.md#L203)에 더해 다른 결제의 복구까지 지연되는 경우다. 리뷰 당시 실제 장시간 장애를 재현하지 않았다.

- [x] `expiredFailedTaskDoesNotStarveOtherDueTasks` 회귀 테스트를 먼저 작성한다. 실행 한도를 2 이상으로 두고 A가 B보다 먼저 선택되도록 기한이 지난 작업 두 건을 준비한다. A를 처리할 때마다 TestTime을 lease보다 길게 이동한 뒤 반영을 실패시킨다. 실제 시간 대기 없이 수정 전 중복 선점과 B의 미처리를 확인한다.
- [x] 한 번의 runOnce에서 처리한 작업 ID를 다음 선점 후보에서 제외하는 방안을 우선 검토한다. 선점한 뒤 메모리에서 버리면 lease와 version을 불필요하게 변경하므로 후보 선택 단계에서 제외한다. 빈 제외 목록과 실행 한도, 기존 SKIP LOCKED 동작도 검증한다.
- [x] 별도 트랜잭션으로 실패 작업을 재예약한다면 PENDING·version·owner를 다시 검사한다. 다른 작업자가 재선점했거나 TX2가 완료한 행을 변경하지 않는다. 재예약 시 Attempt와 작업의 다음 조회 시각을 일치시키고 retry_count 정책을 기록한다.
- [x] 같은 실행에서 A의 반복 조회 없이 B가 PAID·DONE, 원장 1건으로 끝나는지 확인한다. A는 확정되지 않고 원장 0건이어야 한다. 장애 해소 후 다음 선점 가능 시각에 A도 정상 복구돼야 한다.
- [x] 실행 단위 제외만 적용하면 최대 처리 건수가 1인 설정에서는 실행 간 공정성을 보장하지 못한다. 선택한 방식의 보장 범위와 남은 한계를 결정 문서에 적는다.

## M-2. SQL 실패 요약에 확인된 제약 이름만 출력한다

[SqlFailureSummary.of](../../../src/main/java/com/paymentlab/shared/logging/SqlFailureSummary.java#L24) · [SqlFailureSummaryTest](../../../src/test/java/com/paymentlab/shared/logging/SqlFailureSummaryTest.java) · [SQL 로그 결정](../../spec/decisions.md#L146)

Hibernate 7.4.15.Final의 MySQLDialect와 TemplatedViolatedConstraintNameExtractor 바이트코드에서 중복 키 제약 이름을 SQLException 메시지의 문자열 구간으로부터 추출하는 것을 확인했다. 요약기가 메시지를 직접 읽지 않아도 getConstraintName()의 출처는 메시지다. 현재 Mock의 UUID 형식으로 실제 민감값 노출을 재현한 것은 아니다. 기존 테스트는 정상 제약 이름을 직접 주입한다.

- [x] 알려지지 않은 제약 이름, 민감값을 나타내는 테스트 문자열, 허용된 이름 앞에 임의 접두사가 붙은 경우를 추가한다. 요약에 원본 문자열이 포함되지 않아야 한다.
- [x] 마이그레이션에 정의된 진단용 제약 이름과 허용된 테이블 접두사 조합만 정확히 대조한다. 일치하면 미리 정한 식별자를 출력한다. 그 외에는 제약 이름을 생략하거나 고정값 UNKNOWN을 출력한다. 임의 접두사를 그대로 출력하지 않는다.
- [x] 정상적인 원장·멱등 제약 위반의 진단 정보, SQLState·벤더 오류 코드, SQL 원인 없는 경우와 순환 원인 체인 처리를 유지한다. 로그용 정규화가 결제 서비스의 멱등 충돌 판정에 영향을 주지 않도록 한다.
- [x] Hibernate SQL 오류 원문 로그 차단을 유지하고 결제 경로·작업자 롤백 테스트에서 외부 거래 ID와 멱등 키가 출력되지 않는지 확인한다. 결정 문서에 허용 범위와 예외 처리 방식을 기록한다.

## L-1. 선점 자체가 반복 실패할 때의 운영 한계를 기록한다

[RecoveryWorker.java L46–53](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L46) · [RecoveryClaimer.claimNext](../../../src/main/java/com/paymentlab/recovery/application/RecoveryClaimer.java#L43)

M-1은 선점 커밋 후의 실패다. 여기서는 특정 행의 enum 변환 오류 등으로 선점 트랜잭션부터 롤백된다. lease와 alerted_at이 기록되지 않고 runOnce가 끝나므로 다음 폴링에서도 같은 첫 행에서 실패할 수 있다. 뒤의 작업과 30분 알림이 함께 지연될 수 있다.

- [x] 결정 문서에 선점 실패와 반영 실패를 구분하고, 반복되는 선점 실패 로그와 기한이 지난 PENDING 작업의 적체를 함께 확인하는 절차를 적는다.
- [x] 기존 로그로 연속 실패를 구분할 수 있는지 검토하고 필요하면 민감값 없이 진단 정보를 보강한다. DB 전체 장애에서 무제한 즉시 재시도하지 않는다.
- [x] 문제 행 식별·격리는 Phase 2b 운영 기능, 연속 실패와 적체 감시는 Phase 5 후속 후보로 기록한다.

## L-2. WINDOWED 계약의 승인 기록 보존 전제를 명시한다

[Mock DB 설정](../../../mock-gateway/src/main/resources/application.yml#L6) · [AuthorizationStore.inquire](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L101) · [RecoveryApplier](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L110)

앱에 UNKNOWN이 남은 상태에서 Mock DB만 유실되거나 승인 전 시점으로 복원되면, 기한이 지난 조회가 과거 승인 사실을 확인하지 못하고 NOT_PROCESSED를 기록할 수 있다. 앱이 이를 FAILED로 확정하면 같은 주문의 재결제가 허용된다. 기존 재시작 테스트는 같은 DB의 기록이 유지되는 상황을 검증한다.

- [x] [README 배포 안내](../../../README.md)와 결정 문서에 WINDOWED 판정은 결제사 승인 기록의 연속적인 보존을 전제로 한다고 명시한다. 빈 DB 자동 생성은 최초 기동 편의 기능이며 기록 복구를 보장하지 않는다.
- [x] DB 유실이나 복원 시점 불일치가 의심되면 자동 복구와 신규 결제 유입을 중단하고 승인 기록 및 앱 미확정 건을 대조한 뒤 재개하도록 안내한다. 조회 자체가 만료 판정을 저장할 수 있음을 명시한다.

## 검증 및 완료 보고

리뷰 기준 커밋에서 `./gradlew --offline clean build`가 1분 26초에 성공했다. 앱 247개와 Mock 53개, 총 300개가 통과했고 실패·건너뜀은 0건이었다. `git diff --check 5303900..HEAD`도 통과했다. [Task 8의 5회 반복 및 빈 볼륨 검증](2026-12-19-phase2a-task8-review.md)은 기존 기록을 확인했으며 이번 최종 리뷰에서는 재실행하지 않았다.

수정 후 아래 명령으로 확인한다. 신규 테스트에 따라 전체 개수는 달라질 수 있다.

```bash
./gradlew --offline :test --tests '*RecoveryWorkerTest' --tests '*RecoveryLockingTest' --tests '*SqlFailureSummaryTest' --tests '*PaymentServiceIntegrationTest' --rerun-tasks
./gradlew --offline clean build
git diff --check
```

- [x] 이 문서에 항목별 반영 내용과 미반영 사유, M-1·M-2의 수정 전후 검증 결과, 전체 테스트 수와 실패·건너뜀 수를 기록한다.
- [x] 직접 재현한 현상과 코드 분석으로 판단한 위험을 구분한다. 미실행 검증과 남은 운영 한계도 함께 기록한다.

## 반영 결과

2026-12-19 · 반영 커밋 `5b64849`(구현자: M-1·M-2 코드와 테스트), 후속 커밋(컨트롤러: L-1·L-2와 M-1·M-2 결정 문서, 재리뷰 Minor 문구, 이 기록) · 네 항목 모두 반영, 미반영 없음 · 아키텍처 변경 없음

### 독립 검토 — 직접 재현한 현상과 코드 분석으로 판단한 위험

| 항목 | 구분 | 내용 |
|---|---|---|
| M-1 | **직접 재현** | `claimNextDue`는 `next_run_at, id` 순으로 첫 행을 고르고, 한 실행에서 이미 처리한 작업을 제외하지 않는다. 반영이 실패해도 재예약되지 않으므로 lease가 끝나면 같은 작업이 다시 첫 후보가 된다. 작업 lease(30초)가 InnoDB 기본 lock wait timeout(50초)보다 짧아서 잠금 대기만 길어져도 일어날 수 있다. 수정 전 회귀 테스트에서 한 실행이 A를 **10회** 선점해 처리 한도를 모두 썼고, B는 처리되지 않았다 |
| M-2 | **직접 재현(실제 MySQL)** | Hibernate 7.4.15의 MySQL 추출기는 `Duplicate entry '<값>' for key '<제약>'` 메시지의 문자열 구간에서 제약 이름을 잘라 낸다. 멱등 키 `x' for key 'SENTINEL-CN`으로 중복을 일으키자 `getConstraintName()`이 `SENTINEL-CN`을 돌려줬고, 수정 전 요약에 그대로 출력됐다. 이 값은 클라이언트가 보내는 Idempotency-Key나 결제사가 준 extTxId일 수 있다 |
| L-1 | 코드 분석 | 선점 트랜잭션이 롤백되면 lease와 `alerted_at`이 남지 않고 실행이 끝난다. 원인이 특정 행이면 다음 폴링에서도 같은 첫 행에서 실패한다. 실제 장애 행을 만들어 재현하지는 않았다 |
| L-2 | 코드 분석 | Mock 조회는 기한이 지났는데 기록이 없으면 `NOT_PROCESSED`를 저장한다(`AuthorizationStore.inquire`). 기록이 유실되거나 승인 이전 시점으로 복원되면, 실제로 있던 승인을 미처리로 확정할 수 있다. DB 유실 상황을 재현하지는 않았다 |

### 항목별 반영

| 항목 | 반영 내용 |
|---|---|
| M-1 | `runOnce`가 이번 실행에서 선점한 작업 ID를 모아 `RecoveryClaimer.claimNext(owner, excludedTaskIds)`에 넘긴다. `RecoveryTaskRepository.claimNextDueExcluding`이 **후보 선택 단계에서** `id NOT IN (:excludedIds)`로 제외한다. 선점한 뒤 메모리에서 버리는 방식이 아니므로 lease와 version을 불필요하게 바꾸지 않는다. 제외 목록이 비어 있으면 기존 쿼리를 쓴다(네이티브 쿼리는 빈 IN을 받지 않는다). `FOR UPDATE SKIP LOCKED`, 한 건씩 선점, flush 후 version, 같은 `now`를 유지한다. 별도 재예약 트랜잭션과 `retry_count`·백오프 정책 변경은 추가하지 않았다. 보장: 한 실행 안에서 한 작업은 최대 한 번만 선점된다. 한계: 실행 단위 제외라서 `max-tasks-per-run=1`이면 실행 사이의 공정성이 없고, 계속 실패하는 가장 오래된 작업이 다음 실행에서 먼저 재시도된다. 재예약·격리는 2b에서 다룬다(결정 문서와 설계 §5.4에 기록) |
| M-2 | `SqlFailureSummary`는 마이그레이션에 정의된 제약 이름(18개)과 정확히 일치하거나, 그 제약이 속한 테이블의 접두사(`<table>.`)만 붙은 경우에만 정규 이름을 출력한다. 그 외에는 `constraint=UNKNOWN`이다. 출력은 허용 목록의 키나 상수뿐이므로 입력 문자열이 그대로 나가는 경로가 없다. SQLState·벤더 오류 코드, SQL 원인이 없을 때의 빈 결과, 순환 원인 체인 처리는 유지했다. `PaymentService`의 멱등 충돌 판정은 바꾸지 않았다. Hibernate SQL 오류 원문 로그(`org.hibernate.orm.jdbc.error`) 차단과, 결제 경로·작업자 롤백 테스트의 sentinel 미노출 단언도 그대로다. 대조 테스트는 `CREATE TABLE` 안의 `CONSTRAINT` 줄만 검사한다. 그래서 `ALTER TABLE ... ADD CONSTRAINT`나 `CREATE UNIQUE INDEX`로 추가하는 제약은 직접 확인해야 한다는 점을 주석에 적었다(재리뷰 Minor) |
| L-1 | README "복구 작업 점검"과 결정 문서에 선점 실패와 반영 실패를 실제 로그 문구로 구분해 적었다. 기한이 지난 PENDING 작업 적체를 보는 읽기 전용 SQL(`COUNT`, `MIN(next_run_at)`)과 판단 기준도 넣었다: `oldest`가 계속 같고 `overdue`가 늘면 첫 행에서 막힌 것이다. 기존 로그로 두 실패를 구분할 수 있고, 선점 실패 로그에도 SQL 요약(제약·SQLState·오류 코드)이 붙는다. DB 전체 장애에서는 이전 실행이 끝난 뒤 폴링 간격(fixedDelay, 기본 1초)마다 한 번씩만 시도하며 즉시 반복하지 않는다. 문제 행 식별·격리는 2b 운영 기능, 연속 실패·적체 감시는 Phase 5 후보로 기록했다 |
| L-2 | README "결제사 승인 기록 보존 전제"와 결정 문서에 `WINDOWED` 판정이 결제사 승인 기록의 연속 보존을 전제로 한다고 적었다. 빈 DB 자동 생성은 최초 기동 편의 기능이지 기록 복구가 아니라는 점, 조회 자체가 만료 판정을 저장한다는 점도 적었다. 유실이나 복원이 의심될 때의 절차는 세 단계다: 작업자를 멈추고(`payment.recovery.enabled=false`) 신규 결제를 차단 → 결제사 기록과 앱 미확정 건(SENDING/UNKNOWN, PENDING 작업, 복원 이후의 FAILED)을 대조 → 바로잡은 뒤 재개. 잘못 확정된 건의 정정은 2b 범위다 |

### 검증 결과

| 확인 | 실행자 | 결과 |
|---|---|---|
| M-1 수정 전 | 구현자 | `expiredFailedTaskDoesNotStarveOtherDueTasks` 실패: "expected 1 but was 10"(한 실행에서 A를 10회 선점), B 미처리 |
| M-1 수정 후 | 구현자 | A 조회 1회, 선점 2건, B는 PAID·DONE·원장 1건, A는 미확정·원장 0건. 장애 해소 후 다음 실행에서 A도 PAID(원장 합계 2건). 빈 제외 목록(기존 동작), 처리 한도 준수(`exclusionDoesNotBypassPerRunLimit`), 제외와 정렬(`claimNextDueExcludingSkipsExcludedIdsAndKeepsOrder`) 테스트 추가 |
| M-1 변이 | 컨트롤러 | 제외 목록을 빈 집합으로 바꾸자 `RecoveryWorkerTest` 32개 중 이 테스트만 실패("expected 1L but was 10L"), 복원 |
| M-2 수정 전 | 구현자 | 실제 MySQL 재현에서 요약에 `SENTINEL-CN` 출력. 단위 테스트(알 수 없는 이름, sentinel 포함 이름, 허용 이름 앞 임의 접두사)도 실패 |
| M-2 수정 후·변이 | 구현자 | `constraint=UNKNOWN`. 원문 이름을 그대로 출력하게 되돌리자 5개 테스트 실패, 복원 |
| `./gradlew --offline :test --tests '*RecoveryWorkerTest' --tests '*RecoveryLockingTest' --tests '*SqlFailureSummaryTest' --tests '*PaymentServiceIntegrationTest' --rerun-tasks` | 구현자 | 통과 |
| `./gradlew --offline clean build` (문서 수정 포함) | 컨트롤러 | BUILD SUCCESSFUL, **311/311** (앱 258, Mock 53), 실패 0, 건너뜀 0 |
| `git diff --check` | 컨트롤러 | 깨끗함 |
| 범위로 한정한 재리뷰 | 리뷰어 | 네 항목 모두 해결, 새 Critical·Important 없음. 허용 목록 18개가 V2·V3의 `CONSTRAINT` 정의와 일치함을 직접 대조. README의 로그 문구·속성·UTC 쿼리가 코드와 일치 |

### 미실행 검증과 남은 운영 한계

- 인수·동시성 테스트 5회 반복과 빈 볼륨 최초 기동은 이번에 다시 실행하지 않았다(Task 8 리뷰 기록 참조). 이번 변경은 선점 후보 쿼리와 로그 요약에 한정되며, 전체 테스트에 인수·동시성·잠금 테스트가 포함돼 통과했다.
- L-1과 L-2는 장애 행이나 DB 유실을 실제로 만들어 재현하지 않았고, 운영 절차로만 다룬다.
- `max-tasks-per-run=1`에서는 실행 사이의 공정성이 없다. 실패 작업의 재예약·격리(PARKED)는 2b에서 다룬다.
- `<table>.PRIMARY` 같은 기본 키 중복은 허용 목록에 없어 `UNKNOWN`으로 나온다(auto-increment PK라 사실상 발생하지 않는다).

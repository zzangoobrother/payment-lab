# Phase 2a 미확정 승인 복구 구현 계획 리뷰

2026-12-18 · 수정 후 구현 착수 권장 · High 3건, Medium 5건, Low 2건

## Claude Code 작업 요청

[구현 계획](../plans/2026-12-18-phase2a-recovery.md)을 [최신 설계](../specs/2026-12-18-phase2a-recovery-design.md), [설계 결정](../../spec/decisions.md), 현재 코드와 대조해 아래 지적을 검토한다. 타당한 항목은 해당 Task의 변경 파일, 인터페이스, 구현 순서와 테스트에 반영한다. 이번 작업은 **구현 계획 문서 수정까지**다. 코드 작성, 마이그레이션 적용, 커밋은 진행하지 않는다.

Task 1~8의 구성과 결과 반영 공용화, 한 건씩 선점하는 방식, 트랜잭션 밖 결제사 호출, 자동 재승인 금지를 유지한다. [이전 설계 리뷰](2026-12-18-phase2a-recovery-design-review.md)에서 다룬 계약 버전, 금액 대조, 재선점, 알림, 시각 정밀도 검증도 유지한다. 두 리뷰의 항목 번호는 각 문서 안에서만 사용한다.

아래 행 번호는 검토 당시 계획 기준이다. 정적 검토에서 확인한 위험이며 구현 후 테스트로 확인할 사항을 함께 적었다. 수정 후 항목별 반영 위치와 미반영 사유를 보고한다.

## High

### H-1. 선점 결과에 커밋 전 버전이 담기면 정상 반영까지 거부된다

**Task 4, 7 · L211, L335–336**

JPA가 변경 내용을 flush할 때 `@Version`을 올리면, 선점 직후 만든 불변 `ClaimedTask`에는 0이 담기고 커밋된 행의 버전은 1이 된다. 작업자는 자신이 선점한 작업까지 오래된 결과로 판단한다. 재선점할 때마다 반복될 수 있다.

- 선점 및 `markAlerted` 등 모든 변경을 끝낸 후 명시적으로 flush한다. 그 뒤 엔티티에서 버전을 읽어 반환 객체를 만든다. 버전을 수동으로 증가시키지 않는다.
- `claimedVersionMatchesCommittedDatabaseVersion`에서 선점 트랜잭션이 끝난 뒤 별도 트랜잭션으로 DB 버전을 읽어 비교한다. 알림이 발생하는 경우도 포함한다.
- `firstClaimCanApplyResultWithoutReclaim`에서 최초 선점으로 DONE과 원장 1건을 확인한다. 기존 재선점 후 늦은 결과 폐기 테스트도 유지한다.

### H-2. 선점 중 추가 잠금으로 TX2와 교착될 수 있다

**Global Constraints, Task 4, 7 · L18, L212, L335–336**

TX2가 Attempt를 잠그고 작업 행을 기다리는 동안, 작업 행을 먼저 잠근 선점자가 Attempt의 비관적 잠금을 요청하면 순환 대기가 생긴다. 첫 쿼리의 `SKIP LOCKED`는 후속 쿼리의 잠금 대기를 막지 못한다.

- 선점 단계의 잠금 대상은 recovery_task로 한정한다. 조회 요청 및 알림에 필요한 상위 행은 일반 SELECT로 읽는다. 여러 테이블을 함께 잠그는 JOIN이나 기존 비관적 잠금 조회 메서드 재사용을 피한다.
- 반영 단계에서는 Payment → Leg → Attempt → recovery_task 순서로 잠그고 소속, 활성 시도, 상태, 버전, 소유자를 다시 확인한다.
- 실제 MySQL에서 TX2가 Attempt를 잠근 동안 선점자가 작업을 잠그고 조회 정보를 읽도록 순서를 제어한다. 선점이 완료되고 TX2가 확정한 뒤 늦은 작업자 결과가 무시되는지 제한 시간 안에 검증한다.

### H-3. 고정 시계 경합 테스트가 상충하는 두 판정을 만들지 못한다

**Task 1, 2 · L85, L136–139, L146**

만료 조건은 `now - requestedAt > window`다. 정확히 경계에 시계를 고정하면 기록 없는 조회는 NOT_FOUND만 반환한다. 100회 반복해도 승인 INSERT와 만료 후 tombstone INSERT의 충돌을 검증할 수 없다.

같은 requestId와 requestedAt으로 승인이 기한 내 판정을 마친 직후 INSERT 전에 멈춘다. 시계를 경계보다 1μs 뒤로 옮겨 조회도 행이 없음을 확인한 뒤 INSERT 전에 멈춘다. 테스트용 동기화 지점으로 각 요청을 아래 순서대로 재개해 먼저 쓰는 쪽의 커밋을 보장한다. 각 경우에는 새 requestId를 사용한다.

| 먼저 커밋한 행 | 승인 응답 | 조회 응답 |
|---|---|---|
| APPROVED | 200 APPROVED | 같은 extTxId와 금액의 APPROVED |
| NOT_PROCESSED | 410 | NOT_FOUND_FINAL |

두 경우 모두 최종 행 1건과 양쪽 응답을 확인한다. 중복 키가 발생한 쪽에서 먼저 커밋된 행을 실제로 읽을 수 있도록 트랜잭션 경계와 재조회 방법을 명시한다. 기존 반복 테스트는 보조 검증으로 유지할 수 있다.

## Medium

### M-1. Task 1에서 생성자 호출부와 접근자 변경이 누락됐다

**Task 1 · L74–87, L108**

`AuthorizationRequest`에 필수 인자를 추가하는 커밋에 다음 파일도 포함한다.

- [AuthorizationRequestTest.java](../../../src/test/java/com/paymentlab/gateway/port/AuthorizationRequestTest.java#L12)의 생성자 호출과 마스킹 검증
- [HttpPaymentGatewayTest.java](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L36)의 생성자 호출 두 곳(L36, L241)과 요청 본문 검증
- [PaymentAttempt.java](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java)의 `createdAt()` 접근자 추가

전체 호출부를 검색해 Task 1만 적용해도 앱과 Mock 테스트가 컴파일되고 통과하도록 한다. Task 4의 마이크로초 절삭 검증은 유지한다.

### M-2. LEGACY의 NOT_SENT 전이를 도메인에서도 차단한다

**Task 4, 7 · L205–206, L353–354**

`markNotSent`의 선행 조건에 WINDOWED를 추가한다. LEGACY라면 상태나 일정을 변경하기 전에 거부한다. 작업자는 기존 설계대로 LEGACY의 NOT_FOUND_FINAL을 UNKNOWN으로 처리하고 재예약한다.

- `legacyAttemptCannotBeMarkedNotSent`에서 SENDING과 UNKNOWN 양쪽의 직접 호출을 검증한다.
- 기존 금액 불일치 테스트를 APPROVED와 DECLINED 모두에 적용한다. UNKNOWN 유지, 원장 0건, 같은 주문 409, 민감한 값 없는 경고를 확인한다.

### M-3. 커밋 후 알림에 필요한 값이 반환 객체에 없다

**Task 7 · L335, L359**

현재 ClaimedTask에는 paymentId, retryCount, lastOutcome이 없다. 선점 시점의 정보를 담은 `RecoveryAlert(paymentId, attemptId, retryCount, elapsed, lastOutcome)`를 선택적으로 반환하는 방법을 권장한다. 별도 재조회 없이 커밋 후 로그를 남기고 첫 조회 전 lastOutcome이 비어 있는 경우도 처리한다.

반영 롤백 테스트는 매회 작업 lease가 만료되도록 시계를 30초보다 더 이동한다. 실제로 세 번 선점과 반영 시도가 있었는지 확인한 뒤 WARN 1회와 alerted_at 유지를 검증한다. 시간이 고정되면 두 번째부터 작업을 건너뛰어도 로그 횟수 검증이 통과할 수 있다.

### M-4. 스케줄러 등록과 자동 실행을 검증한다

**Task 7 · L327, L333–338, L340**

현재 앱에 `@EnableScheduling`이 없고 계획의 테스트는 모두 runOnce를 직접 호출한다. 스케줄링 활성화 위치와 RecoveryProperties 등록 방식을 변경 파일에 명시한다.

- 기본 통합 테스트에서는 enabled=false로 스케줄러 빈이 없는지 확인한다.
- 별도 컨텍스트의 `schedulerAutomaticallyRecoversDueTask`에서는 enabled=true로 실행한다. 기한이 된 작업을 준비하고 runOnce를 직접 호출하지 않은 채 제한 시간 안에 PAID, DONE, 원장 1건을 확인한다. 다른 테스트의 공유 DB를 계속 폴링하지 않도록 종료 시 컨텍스트를 닫는다.

### M-5. Mock 재시작 테스트를 공유 컨테이너에서 분리한다

**Task 8 · L383, L396–400**

[IntegrationTest.java](../../../src/test/java/com/paymentlab/support/IntegrationTest.java)는 JVM에서 Mock과 MySQL을 공유한다. 공유 Mock을 중지하고 새로 시작하면 매핑 포트가 달라져 기존 Spring 컨텍스트가 이전 URL을 사용할 수 있다. 메모리 통계와 테스트 시계도 초기화될 수 있다.

별도 DB에 연결한 전용 Mock A에서 승인 후 종료하고, 같은 DB로 전용 Mock B를 시작한다. B의 새 주소로 조회해 동일한 extTxId와 금액, DB 승인 행 1건, B의 승인 호출 0회를 확인한다. 공유 Mock은 유지한다. 테스트 클래스를 분리하면 Task 8 실행 명령과 예상 테스트 수에도 반영한다.

## Low

### L-1. 첫 조회 시점과 재조회 간격을 구분한다

**Task 5, 7 · L259, L334, L344, L351**

| 기준 시점 | 다음 조회까지 기본 시간 |
|---|---|
| TX2 Unknown | 5초 |
| TX2 미실행 | TX1의 SENDING lease 만료 시점인 생성 후 10초 |
| 첫 조회 미확정 후 retry_count 1 | 15초 |
| 두 번째 미확정 후 retry_count 2 | 60초 |
| 세 번째 이후 | 300초 |

증가 후 retry_count를 쓰는 현재 계획 기준이다. 최초 예약과 재예약 중 jitter를 적용하는 범위, 300초 상한이 적용되는 시점을 명시한다. 결정적 테스트에서는 jitter 계수를 1.0으로 고정한다.

### L-2. 로컬 최초 실행에서 MySQL 준비 완료를 기다린다

**Task 1, 8 · L106, L404**

단순 depends_on은 DB 접속 준비까지 보장하지 않는다. MySQL healthcheck와 Mock의 `depends_on.mysql.condition: service_healthy`를 계획에 추가한다. 기존 볼륨은 보존하고 별도 빈 볼륨에서 최초 기동 시 Mock Flyway와 승인 요청까지 성공하는지 검증한다.

## 수정 완료 기준

- [ ] H-1~H-3의 실패 조건과 각각을 재현하는 테스트가 구현 순서에 포함된다.
- [ ] Task 1만으로 변경된 생성자와 접근자를 사용하는 코드가 모두 컴파일되도록 파일 목록을 맞춘다.
- [ ] 계약 위반 방어, 알림 데이터 전달, 스케줄러 자동 실행, 재시작 격리 검증을 해당 Task에 연결한다.
- [ ] 백오프와 최초 기동 조건을 명시하고 테스트 클래스, 실행 명령, 예상 건수를 일치시킨다.
- [ ] 원래 계획의 Review Focus와 T03·T04·확정 미처리 검증을 유지하고 항목별 반영 결과를 보고한다.

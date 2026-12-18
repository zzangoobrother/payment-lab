# Phase 2a Task 1 코드 리뷰 — Mock 승인 영속화와 유효 기한

2026-12-18 · High 2건, Medium 3건, Low 2건 · Task 2 착수 전 보완 권장

## Claude Code 작업 요청

`ac529bd`와 `a3a3565`의 변경분을 [구현 계획 Task 1](../plans/2026-12-18-phase2a-recovery.md#L70), [설계 §5.1](../specs/2026-12-18-phase2a-recovery-design.md#L71)과 대조한다. 아래 지적을 검토해 타당한 항목을 **Task 1 코드, 테스트, 설정, 배포 문서에 반영**한다. Task 2 조회 API 구현은 범위에서 제외한다. 완료 후 항목별 수정 내용, 미반영 사유, 실제 실행한 검증과 남은 제약을 보고한다.

requestId 기본키로 판정을 하나로 확정하는 구조, INSERT 중복 시 별도 autocommit 문장으로 재조회하는 방식, 승인 저장 후 응답 지연, authToken 마스킹을 유지한다. 특히 NOT_PROCESSED는 금액이 null이거나 달라도 410으로 처리하는 후속 커밋의 동작을 보존한다.

## High

### H-1. 기본 환경에서도 승인 기록과 미처리 판정을 삭제할 수 있다

[AdminController](../../../mock-gateway/src/main/java/com/mockpg/AdminController.java)와 [AuthorizationStore.reset](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java)의 `POST /admin/reset` 경로가 설정과 무관하게 전체 테이블을 삭제한다.

승인 저장 후 앱 TX2가 실패한 상태에서 초기화하면 향후 WINDOWED 복구 조회가 기한 경과 후 NOT_FOUND_FINAL을 반환할 수 있다. 이미 승인된 주문이 FAILED로 닫히면 재결제가 허용된다. NOT_PROCESSED 행 삭제도 같은 requestId의 후속 승인을 막던 근거를 없앤다.

- 초기화 핸들러를 별도 컨트롤러로 분리하고 `mockpg.admin.reset-enabled=true`일 때만 등록한다. 기본값은 false로 두고 Compose 기본 환경에서 활성화하지 않는다. `GET /admin/stats`는 컨테이너 준비 확인에 계속 사용한다.
- [Mock 승인 테스트](../../../mock-gateway/src/test/java/com/mockpg/AuthorizationControllerTest.java)와 [앱 통합 테스트](../../../src/test/java/com/paymentlab/support/IntegrationTest.java) 등 초기화가 필요한 환경에서만 명시적으로 켠다. 앱 통합 테스트의 Mock 컨테이너 환경 변수는 `MOCKPG_ADMIN_RESET_ENABLED=true`로 설정한다.
- 별도 기본 설정 테스트에서 APPROVED와 NOT_PROCESSED 행을 준비한 뒤 reset이 404이고 두 행의 상태와 기존 extTxId가 보존되는지 확인한다. 테스트 데이터는 고유 ID를 사용하거나 테스트 전용 JDBC로 정리한다. 활성화된 환경의 reset은 기존대로 204, 테이블과 카운터 초기화를 검증한다.

### H-2. 새 Mock을 먼저 배포하면 Phase 1 승인 요청이 400으로 거절된다

[AuthorizationController](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationController.java)는 requestedAt을 필수로 검사한다. [설계의 배포 순서](../specs/2026-12-18-phase2a-recovery-design.md#L89)대로 결제 유입을 유지한 채 Mock만 먼저 교체하면 기존 앱은 requestedAt을 보내지 않아 400을 UNKNOWN으로 처리한다. 이후 V3에서 LEGACY로 분류되면 NOT_FOUND_FINAL로도 실패를 확정할 수 없다.

**권장안은 중단 배포다.** [README](../../../README.md)와 설계 §5.1에 다음 절차를 명시한다.

1. 신규 결제 유입을 차단하고 진행 중인 승인 요청과 TX2 종료를 확인한다.
2. 기존 미확정 거래를 확인하고 별도로 추적한다. 메모리 기록이 사라진 기존 거래는 새 DB의 기록 부재만으로 실패 처리하지 않는다.
3. 새 Mock을 배포해 DB 마이그레이션 및 준비 상태를 확인한다.
4. requestedAt을 전송하는 앱으로 교체하고 구버전 인스턴스가 더 이상 승인 요청을 보내지 않는지 확인한 후 결제를 재개한다.

무중단 배포가 필요하다면 구버전 요청을 처리하는 별도 LEGACY 계약을 먼저 정의한다. requestedAt 누락 시 임의로 현재 시각을 채워 WINDOWED로 취급하지 않는다.

## Medium

### M-1. 만료 판정과 기록에 서로 다른 시각이 쓰인다

[AuthorizationStore.authorize 및 insertOrLoad](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java)에서 각각 clock.now()를 호출한다. StoreHooks에서 시계를 이동하면 기한 내 승인인데 created_at은 기한 이후로 보일 수 있다. 이 차이 자체가 중복 승인을 일으키지는 않는다.

- 권장안은 authorize 시작 시 한 번 읽은 now를 만료 판정과 INSERT에 함께 전달하는 방식이다. requested_at에는 원 요청 시각을 유지한다.
- StoreHooks에서 판정 후 시계를 이동해도 저장된 created_at이 판정 시각과 일치하는지 확인한다. 실제 저장 시각을 기록하는 의도라면 의미와 경계 테스트의 기대값을 문서화한다.

### M-2. requestId 길이 초과를 DB 접근 전에 거부한다

[Mock 스키마](../../../mock-gateway/src/main/resources/db/migration/V1__mock_authorization.sql)의 request_id는 VARCHAR(64)다. 현재 승인 컨트롤러는 null과 공백만 확인하므로 초과 입력이 DB 예외와 500으로 이어질 수 있다.

- requestId 길이 상한을 64자로 명시하고 초과 시 저장 전에 400을 반환한다. 향후 조회 API에서도 재사용할 수 있도록 길이 기준을 한 곳에 둔다.
- 64자 요청 성공, 65자 요청 400, requestedAt 누락 및 형식 오류 400을 검증한다. 거부된 요청은 DB 행을 만들지 않아야 한다.

### M-3. Compose 준비 확인을 TCP 연결 기준으로 바꾼다

[Docker Compose](../../../docker-compose.yml)의 mysqladmin ping은 localhost에서 Unix socket을 사용할 수 있다. 빈 볼륨 초기화 중 임시 서버에 연결되면 Mock이 TCP로 접속할 준비가 되기 전에 healthy로 판정할 수 있다.

- healthcheck에서 `mysql --protocol=TCP -h 127.0.0.1`로 인증 후 `SELECT 1`을 실행한다. 기존 service_healthy 의존성을 유지하고 타임아웃을 지정한다.
- 기존 데이터와 컨테이너를 건드리지 않도록 별도 빈 볼륨, 충돌 없는 컨테이너 이름과 포트로 최초 기동을 검증한다. MySQL 준비, Mock Flyway 완료, stats 200, 승인 200까지 확인한다. 기존 볼륨은 삭제하지 않는다.

## Low

### L-1. 중복된 멱등성 테스트를 기한 경과 후 재요청 사례로 바꾼다

[AuthorizationControllerTest](../../../mock-gateway/src/test/java/com/mockpg/AuthorizationControllerTest.java)의 sameRequestIdReturnsSameResult는 호출 수와 승인 건수까지 확인하므로 유지한다. sameRequestIdSameAmountReturnsStoredResult를 다음 시나리오로 교체한다.

- 기한 내 승인 후 시계를 10분 이동한다. **최초 요청과 같은 requestedAt**, requestId, 금액으로 다시 요청한다.
- 기존 APPROVED 결과와 같은 extTxId가 200으로 반환되고 approvedCount는 1이어야 한다. 만료된 최초 요청의 410과 구분한다.

### L-2. 동시성 테스트의 대기 시간과 스레드 정리를 보장한다

같은 테스트 파일의 concurrentSameRequestIdApprovesOnce에서 ready.await()와 Future.get()에 제한 시간을 둔다. 실패 시 대기 중인 스레드도 풀리도록 finally에서 go.countDown()과 pool.shutdownNow()를 실행한다. 각 응답의 200과 유효한 extTxId, 전체 승인 행 1건을 확인한다. 같은 원칙을 향후 Task 2 경합 테스트에도 적용한다.

## 완료 검증

- [x] Mock 집중 테스트를 `./gradlew :mock-gateway:test --tests '*AuthorizationControllerTest' --rerun-tasks`로 실행한다.
- [x] `./gradlew test`로 설정 비활성화 테스트와 앱 통합 테스트를 포함한 전체 회귀 결과를 확인한다.
- [x] 빈 볼륨 기동 결과와 기본 환경의 reset 차단 여부를 기록한다.
- [x] README와 설계 문서의 배포 순서가 일치하고 요청 누락 시 400 계약과 모순되지 않는지 확인한다.

리뷰 당시 기존 Gradle XML에는 앱 129건과 Mock 18건이 모두 통과한 것으로 기록돼 있었다. 리뷰 과정에서 테스트를 재실행하지 않았으므로 수정 후 실행 결과를 별도로 보고한다.

## 반영 결과

2026-12-18 커밋 `8a63934`에서 7건을 모두 반영했다. 미반영 항목은 없다. 다음 동작은 바꾸지 않았다.
- requestId 기본키 단일 판정
- 중복 키 발생 시 별도 autocommit 문장으로 재조회
- 승인 저장 후 응답 지연
- authToken 마스킹
- NOT_PROCESSED 행은 금액과 무관하게 410

### 수정 전 재현

회귀 테스트를 먼저 추가했고, 수정 전에 3건이 실패했다. requestId 64자 상한, `created_at`이 판정 시각과 같은지, 기본 설정에서 reset이 404인지(`ResetDisabledTest`)다. requestId 상한 상수를 쓰는 테스트는 상수를 만들기 전에는 컴파일되지 않았다.

### 항목별 반영

| 항목 | 반영 |
|---|---|
| H-1 reset 기본 비활성 | `ResetAdminController`로 분리했다. `mockpg.admin.reset-enabled=true`일 때만 등록되고 기본값은 false다. `AdminController`에는 `GET /admin/stats`만 남겼다. Mock 테스트와 앱 `IntegrationTest`(`MOCKPG_ADMIN_RESET_ENABLED=true`)에서만 켜고, compose에는 Mock admin 환경 변수를 두지 않는다. `ResetDisabledTest`는 별도 컨텍스트에서 확인한다: reset 404, APPROVED·NOT_PROCESSED 행의 status와 extTxId 보존, 고유 ID 사용과 finally 정리. 활성 경로의 `resetClearsState`(204, 테이블·카운터 초기화)는 그대로다 |
| H-2 중단 배포 | README와 설계 §5.1에 4단계 중단 배포 절차를 넣었다: 유입 차단 → 기존 미확정 추적 → 새 Mock 배포 → 앱 교체 후 재개. 무중단 배포가 필요하면 별도 LEGACY 계약을 먼저 정의해야 한다. `requestedAt` 누락을 현재 시각으로 채워 WINDOWED로 취급하지 않으며 400을 유지한다(코드와 `missingRequestedAtIs400WithoutRow`가 일치) |
| M-1 단일 시각 | `authorize`가 `now`를 한 번 읽어 만료 판정과 `created_at`에 같이 쓴다. `requested_at`은 원 요청 값이다. `createdAtEqualsDecisionTimeEvenIfClockMovesAfterDecision`은 판정 뒤 훅에서 시계를 30분 옮겨도 `created_at`이 판정 시각인지 확인한다 |
| M-2 requestId 길이 | `AuthorizationStore.REQUEST_ID_MAX_LENGTH = 64`(public, Task 2 조회 API에서 재사용). 컨트롤러가 저장 전에 400으로 거부한다. 테스트: 64자 200, 65자 400(행 0), requestedAt 누락·형식 오류 400(행 0) |
| M-3 TCP healthcheck | `mysql --protocol=TCP -h 127.0.0.1 -uroot -proot -e "SELECT 1"`로 바꾸고 timeout 5s, start_period 10s를 지정했다. `service_healthy`는 유지했다 |
| L-1 기한 후 재요청 | `sameRequestRetriedAfterWindowReturnsStoredApproval`: 기한 안에서 승인한 뒤 시계를 10분 옮기고 같은 requestedAt·requestId·금액으로 재요청한다. 200, 같은 본문, approvedCount 1. `sameRequestIdReturnsSameResult`는 유지했다 |
| L-2 동시성 테스트 | `ready.await`, `go.await`, `Future.get`에 제한 시간을 두고, finally에서 `go.countDown()`과 `pool.shutdownNow()`를 실행한다. 각 응답 200, extTxId 형식, 승인 행 1건을 단언한다. Task 2 경합 테스트에도 같은 원칙을 적용한다 |

### 검증

| 확인 | 결과 |
|---|---|
| `./gradlew :mock-gateway:test --tests '*AuthorizationControllerTest' --rerun-tasks` | 통과 |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 153/153 (앱 129, mock-gateway 24), 실패·건너뜀 0 |
| 기본 환경 reset 차단 | `ResetDisabledTest` 404, 행 보존. 빈 볼륨 기동에서도 reset 404 |
| 빈 볼륨 최초 기동 | 별도 프로젝트 `-p payment-lab-fresh`, override 파일(커밋하지 않음)로 컨테이너 이름과 포트(13306, 18091)를 바꿔 실행했다. MySQL healthy → Mock Flyway 완료 → `GET /admin/stats` 200 → 승인 200 APPROVED를 확인한 뒤 그 프로젝트만 `down -v`로 지웠다. 기존 `payment-lab_mysql-data` 볼륨은 보존됐다 |
| 문서 일관성 | README, 설계 §5.1, 컨트롤러가 모두 "requestedAt 누락은 400"으로 일치한다 |

범위를 좁힌 재리뷰에서 7건 모두 반영됐고 새 결함은 없었다. 다음 네 가지도 확인했다.
- 삭제 SQL은 조건부 reset 경로 하나뿐이다.
- 길이 검사가 모든 DB 문장보다 먼저 실행된다.
- compose에는 Mock admin 기능이 켜지지 않는다.
- healthcheck 비밀번호가 compose 설정과 일치한다.

### 남은 제약

- 앱 `IntegrationTest`의 `MOCKPG_AUTHORIZATION_WINDOW=3650d`는 임시값이다. Task 3에서 앱·Mock 시계를 동기화한 뒤 `5m`으로 되돌린다.
- Mock의 `authorizeCalls`와 `inquireCalls`는 메모리 카운터라 재시작하면 0이 된다. `approvedCount`는 DB 집계다. Task 8의 재시작 테스트는 새 컨테이너의 호출 수만 단언하므로 영향이 없다.
- 문서·설정 항목(H-2, M-3)은 회귀 테스트 대신 문서 대조와 빈 볼륨 기동으로 확인했다.

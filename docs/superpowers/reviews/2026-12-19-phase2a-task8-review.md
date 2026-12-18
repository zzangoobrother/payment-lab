# Phase 2a Task 8 코드 리뷰 — 장애 복구 인수 테스트와 Mock 재시작

2026-12-19 · 검토 범위 `bdf32d6..e8ba118` · High 0건, Medium 2건, Low 3건

**조건부 통과.** 신규 인수 테스트 4개가 통과했다. T04에서 승인 직후 TX2가 실패했다는 증거와 확정 미처리 조회가 Mock DB에 판정을 남겼다는 증거를 보강한다. 이번 변경에서 운영 코드의 결제 정합성 결함은 발견하지 못했다.

## Claude Code 작업 요청

[Task 8 계획](../plans/2026-12-18-phase2a-recovery.md#L459)과 [인수 기준](../specs/2026-12-18-phase2a-recovery-design.md#L237)을 현재 코드와 대조한다. 아래 다섯 항목을 독립적으로 검토하고 타당한 내용을 인수 테스트와 결정 문서에 반영한다. 실제 HTTP 호출, TestTime을 이용한 앱·Mock 시계 동기화, 재시작 테스트의 전용 DB와 컨테이너 격리를 유지한다.

## M-1. T04에서 승인 성공 직후 TX2에 진입했음을 검증한다

[RecoveryAcceptanceTest.t04_transactionFailureIsRecoveredWithoutReauthorization](../../../src/test/java/com/paymentlab/acceptance/RecoveryAcceptanceTest.java#L130) · [PaymentService.pay](../../../src/main/java/com/paymentlab/payment/application/PaymentService.java)

PaymentService는 결제사 호출과 결과 반영에서 발생하는 RuntimeException을 같은 경로로 처리한다. Mock이 승인한 뒤 앱에서 응답을 처리하다 예외가 나면 applyResult에 도달하지 않아도 202 PROCESSING을 반환하고 이후 조회로 PAID가 될 수 있다. 현재 doThrow 설정만으로는 실제 실패 지점을 구별할 수 없다.

- [x] 첫 POST 직후, 시계를 이동하거나 작업자를 실행하기 전에 paymentId로 해당 Attempt ID를 조회한다. Mockito로 `completion.applyResult`가 그 ID와 `GatewayResult.Approved`를 받아 정확히 한 번 호출됐는지 검증한다. 첫 호출에만 예외를 주입하는 기존 동작을 유지한다.
- [x] 같은 시점의 Mock 통계에서 authorizeCalls 1, approvedCount 1, inquireCalls 0을 확인한다. 기존 PROCESSING·SENDING·PENDING 및 원장 0건 단언을 유지한다.
- [x] 가능하면 ArgumentCaptor로 승인 결과의 extTxId를 확보해 복구 후 해당 Attempt에 저장된 값과 비교한다. TX2 내부 변경 후 롤백 검증은 기존 Task 5 통합 테스트에서 계속 담당한다.

## M-2. 늦은 승인 요청 전에 NOT_PROCESSED가 저장됐음을 검증한다

[확정 미처리 인수 테스트](../../../src/test/java/com/paymentlab/acceptance/RecoveryAcceptanceTest.java#L176) · [AuthorizationStore.authorize](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L77) · [AuthorizationStore.inquire](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L100)

만료된 승인 요청도 NOT_PROCESSED 행을 생성할 수 있다. 조회가 판정을 저장하지 않고 NOT_FOUND_FINAL만 반환하는 결함이 생겨도 마지막 승인 요청은 410을 반환할 수 있다. 원래 merchantRequestId를 기준으로 다음 순서를 검증한다.

- [x] 경과 10초의 첫 조회 후 UNKNOWN·NOT_FOUND·PENDING과 Mock 행 0건을 유지한다.
- [x] 5분을 더 이동한 뒤 두 번째 runOnce 직후, **재결제와 원 요청 재전송 전에** mockpg.mock_authorization에 원 요청 행이 정확히 1건이고 status가 NOT_PROCESSED인지 확인한다. 이때 created_at을 포함한 행 값을 보관한다.
- [x] 같은 주문의 다른 키로 201 PAID를 확인하고 원 requestId·requestedAt으로 늦은 승인 요청을 보낸다. 410과 원장 1건을 유지하고 원 요청 행이 여전히 1건이며 저장한 판정과 동일한지 확인한다. 새 결제의 행은 원 요청 건수에 포함하지 않는다.

## L-1. T03·T04의 복구 완료 상태를 함께 검증한다

[T03 복구 후 단언](../../../src/test/java/com/paymentlab/acceptance/RecoveryAcceptanceTest.java#L120) · [T04 복구 후 단언](../../../src/test/java/com/paymentlab/acceptance/RecoveryAcceptanceTest.java#L149)

- [x] 공통 검증 메서드에서 원 paymentId의 GET 200·PAID, Leg APPROVED, Attempt SUCCEEDED, 작업 DONE, lease_owner·lease_until NULL을 확인한다. 해당 결제의 원장 1건과 Mock 승인 호출 1회·조회 호출 1회를 확인한다.
- [x] 복구 후 TestTime을 기존 예약과 lease가 지날 만큼 이동한다. runOnce가 0을 반환하고 승인·조회 호출 수와 원장 건수가 늘지 않는지 확인한다.

## L-2. Mock 재시작 전후 같은 승인 행이 유지되는지 확인한다

[MockRestartAcceptanceTest](../../../src/test/java/com/paymentlab/acceptance/MockRestartAcceptanceTest.java#L38)

- [x] Mock A 승인 직후 전용 DB mockpg_restart에서 request_id, status, ext_tx_id, amount, created_at을 읽어 승인 행 1건과 응답의 일치를 확인한다.
- [x] A 종료 직후, B 기동 직후 첫 조회 전, B 조회 직후에 같은 행을 읽어 최초 값과 비교한다. B의 authorizeCalls 0, inquireCalls 1과 기존 조회 응답 단언을 유지한다.
- [x] 공유 Mock은 계속 실행한다. 전용 컨테이너와 전용 DB만 정리하고 기존 finally 정리를 유지한다.

## L-3. 만료된 승인 요청에 대한 기존 판정 우선 규칙을 명시한다

[decisions.md 유효 기한과 만료 경계](../../spec/decisions.md#L130) · [AuthorizationController](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationController.java#L42)

- [x] 만료 후 모든 승인이 410이라는 설명을 아래 표에 맞게 수정한다. 정확히 기한과 같은 시각은 유효하며 1μs 뒤부터 만료된다는 경계와 동시 요청에서 먼저 저장된 판정을 재사용하는 규칙을 유지한다.

| 만료된 승인 요청의 판정 조건 | 응답과 저장 동작 |
|---|---|
| 기존 행이 없고 미처리 판정 저장에 성공 | 410, NOT_PROCESSED 저장 |
| 기존 APPROVED 또는 DECLINED, 동일 금액 | 200, 기존 판정 반환 |
| 기존 APPROVED 또는 DECLINED, 다른 금액 | 409, 기존 판정 유지 |
| 기존 NOT_PROCESSED | 금액과 무관하게 410, 기존 판정 유지 |

## 검증 및 완료 보고

리뷰 당시 아래 첫 명령을 1회 실행해 RecoveryAcceptanceTest 3개와 MockRestartAcceptanceTest 1개가 모두 통과했다. 5회 반복, 전체 빌드, 빈 볼륨 기동은 리뷰 당시 별도로 확인하지 않았다.

```bash
./gradlew --offline :test --tests '*RecoveryAcceptanceTest' --tests '*MockRestartAcceptanceTest' --rerun-tasks
for i in 1 2 3 4 5; do
  ./gradlew --offline :test --tests '*RecoveryAcceptanceTest' --tests '*MockRestartAcceptanceTest' \
    --tests '*PaymentConcurrencyAcceptanceTest' --tests '*RecoveryLockingTest' --rerun-tasks -q || break
done
./gradlew --offline clean build
```

- [x] 반복 실행은 실제 성공 횟수를 기록한다. 실패하면 테스트를 완화하기 전에 잠금 순서, version 검사, 시계 동기화를 조사한다.
- [x] Task 8 계획의 빈 볼륨 최초 기동 결과를 확인한다. 재검증할 때는 [Compose 설정](../../../docker-compose.yml)의 고정 컨테이너 이름과 호스트 포트가 별도 프로젝트에서도 충돌할 수 있으므로 격리 여부를 먼저 확인한다. 기존 볼륨을 보존하고 MySQL healthcheck, Mock 마이그레이션, local 앱 기동과 결제 201 PAID 결과를 기록한다.
- [x] 항목별 반영 내용, 미반영 사유, 실제 실행한 명령과 결과, 미확인 사항을 이 문서에 기록한다. 이전 실행 기록과 이번 검증 결과를 구분한다.

## 반영 결과

2026-12-19 · 반영 커밋 `ca9a91c`(구현자: 인수 테스트 보강), 후속 커밋(컨트롤러: L-3 결정 문서 표, 이 기록) · 다섯 항목 모두 반영, 미반영 없음 · 운영 코드 변경 없음

### 독립 검토

- **M-1 사실 확인.** `PaymentService.pay`는 `gateway.authorize`와 `completion.applyResult`를 같은 `try`에 두고 `RuntimeException`을 한 곳에서 잡는다. 그래서 `202 PROCESSING`과 이후 PAID만으로는 실패 지점이 TX2라고 증명할 수 없었다.
- **M-2 사실 확인.** Mock은 만료된 승인 요청에서도 `NOT_PROCESSED` 행을 만든다(`AuthorizationStore.authorize`). 조회가 판정을 저장하지 않는 결함이 있어도 마지막 늦은 승인은 410을 받는다.
- **L-3 사실 확인.** 리뷰의 표는 `AuthorizationStore.authorize`와 일치한다. 코드에는 경우가 하나 더 있었다. 조회가 먼저 미처리를 확정했다면, 기한 안에 들어온 승인 요청도 기존 `NOT_PROCESSED` 때문에 410이다. 이 경우를 표에 명시했다.

### 항목별 반영

| 항목 | 반영 내용 |
|---|---|
| M-1 | T04에서 첫 POST 직후, 시계 이동과 작업자 실행 전에 확인한다. 결제의 Attempt ID를 조회하고, `completion.applyResult`가 그 ID와 `GatewayResult.Approved`로 정확히 1회 호출됐는지 `ArgumentCaptor`로 검증한다. 같은 시점 Mock 통계는 승인 1, 승인 성공 1, 조회 0이다. 기존 PROCESSING·SENDING·PENDING·원장 0건 단언과 첫 호출만 실패시키는 주입은 유지했다. 복구 뒤 Attempt의 `ext_tx_id`가 캡처한 `extTxId`와 같은지 확인한다. 호출 횟수 검증이 작업자 실행보다 앞에 있어 복구 단계의 호출이 횟수에 섞이지 않는다(재리뷰 확인) |
| M-2 | 경과 10초의 첫 조회 뒤 UNKNOWN·NOT_FOUND·PENDING과 Mock 행 0건을 유지한다. 5분 뒤 두 번째 실행 직후, **재결제와 늦은 승인 전에** `mockpg.mock_authorization`에서 원 `request_id` 행이 정확히 1건이고 `NOT_PROCESSED`인지 확인하고, `created_at`을 포함한 행 전체를 보관한다. 새 키 결제 201 PAID와 늦은 승인 410 뒤에도 원 요청 행은 1건이고 보관한 값과 같다. `request_id`로 필터하므로 새 결제의 행은 세지 않는다 |
| L-1 | 공통 검증 `assertRecoveredToPaidAndQuiescent`를 T03과 T04가 함께 쓴다. 확인 항목: GET 200 PAID, Leg APPROVED, Attempt SUCCEEDED, 작업 DONE, `lease_owner`·`lease_until` NULL, 해당 결제의 원장 1건, Mock 승인 1회·조회 1회. 이어서 91초를 옮겨 기존 예약과 lease를 지나게 한 뒤, `runOnce`가 0을 반환하고 호출 수와 원장 수가 늘지 않는지 확인한다 |
| L-2 | Mock 재시작 테스트가 전용 DB `mockpg_restart`의 행(request_id, status, ext_tx_id, amount, created_at)을 네 지점에서 최초 값과 비교한다: A 승인 직후(응답과 일치, 1건), A 종료 직후, B 기동 직후(첫 조회 전), B 조회 직후. B의 승인 0회·조회 1회와 기존 응답 단언, 공유 Mock 유지, finally 정리는 그대로다 |
| L-3 | `docs/spec/decisions.md` "유효 기한과 만료 경계"에서 "만료 뒤 승인 요청은 410" 문장을 판정 표로 바꿨다. 이미 저장된 판정이 우선하고 동시 요청은 먼저 저장된 판정을 재사용한다. 만료+행 없음은 410과 `NOT_PROCESSED` 저장, 만료+같은 금액의 기존 확정은 200, 만료+다른 금액은 409, 기존 `NOT_PROCESSED`는 만료 여부·금액과 무관하게 410. 정확히 기한 시각은 유효하고 1μs 뒤부터 만료라는 경계 문장은 유지했다 |

함께 반영한 Task 8 내부 리뷰 Minor:
- 공유 MySQL에서 다른 DB로 접속하는 코드를 `IntegrationTest.mockDbConnection(database)` 하나로 모았다.
- 재시작 테스트의 `requestedAt`을 마이크로초로 절삭했다.
- 응답 파싱 도우미는 `paymentId`가 없으면 NPE 대신 상태 코드와 본문을 담아 실패한다.
- `IntegrationTest`의 정적 접근자가 공유 컨테이너를 기동한다는 주석을 달았다.

### 검증 결과

이전 실행 기록(`e8ba118`, Task 8 최초 구현)과 구분해, 아래는 모두 이번 반영 후(`ca9a91c` 이후) 실행한 결과다.

| 확인 | 실행자 | 결과 |
|---|---|---|
| M-2 변이 | 컨트롤러 | Mock `inquire`에서 `NOT_PROCESSED` 저장을 빼고 응답만 `NOT_FOUND_FINAL`로 돌려주게 바꿨다. `RecoveryAcceptanceTest` 3개 중 `notSentIsProvenAfterWindowAndOrderCanBePaidAgain`만 "Expected size: 1 but was: 0"으로 실패했다. 이전 테스트는 늦은 승인이 행을 새로 만들어 이 결함을 놓쳤을 것이다. 복원 완료 |
| M-1 수정 전 실패 | — | 별도 실패 실험은 하지 않았다. 호출 기록 검증이라, 실패가 TX2 진입 전에 일어났다면 `applyResult` 호출이 0회가 되어 실패한다 |
| `./gradlew --offline :test --tests '*RecoveryAcceptanceTest' --tests '*MockRestartAcceptanceTest' --rerun-tasks` | 구현자 | 4/4 통과 |
| 5회 반복(이 문서의 명령 그대로, 동시성·잠금 테스트 포함) | 구현자 | **5/5 성공**(iter 1~5 exit 0) |
| `./gradlew --offline clean build` | 컨트롤러(변이 복원 후 Mock 이미지 재빌드 포함) | BUILD SUCCESSFUL, **296/296** (앱 243, Mock 53), 실패·건너뜀 0 |
| `git diff --check` | 컨트롤러 | 깨끗함 |
| 빈 볼륨 최초 기동 | 구현자 | 먼저 격리를 확인했다. `docker ps -a`에 `payment-lab-*` 컨테이너가 없고 3306·8091·8080이 비어 있었다(다른 컨테이너는 postgres 5432와 testcontainers뿐). 이어서 `docker compose -p payment-lab-fresh up -d --build` 실행. 진행: MySQL healthy → Mock 기동 → `mockpg` 생성(`flyway_schema_history` 버전 1) → bootRun(local) → 주문 삽입 → `curl` 결제 `HTTP/1.1 201`, `"status":"PAID"`. 구현자가 띄운 앱 프로세스만 종료하고 `docker compose -p payment-lab-fresh down -v` 실행 |
| 기존 볼륨 보존 | 컨트롤러 | `docker volume ls`에 `payment-lab_mysql-data` 남아 있음 |
| 범위로 한정한 재리뷰 | 리뷰어 | 다섯 항목과 Minor 모두 해결, 새 Critical·Important 없음, 플래키 위험 없음(`@BeforeEach` 정리, spy 자동 리셋, `TestTime`의 결정적 시각) |

### 남은 사항

- 재리뷰 Minor(스타일): 재시작 테스트의 정적 접근자 주석 위치, 두 테스트의 `ResultSet` → `List<Map>` 변환 루프 중복, import 순서와 완전한 `java.sql.Connection` 표기. Phase 2a 최종 리뷰에서 정리한다.
- compose 파일의 고정 컨테이너 이름과 호스트 포트 때문에, 기본 프로젝트가 떠 있으면 별도 프로젝트로도 빈 볼륨 검증을 할 수 없다. 이번에는 둘 다 비어 있음을 확인한 뒤 실행했다.

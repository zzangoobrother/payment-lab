# Phase 1 Task 7 코드 리뷰 — T01·T02 동시성 인수 테스트

2026-12-16 · 검토 범위 `d4a7119..701f77e` · [Task 7 계획](../plans/2026-12-14-phase1-payment-core.md#task-7-동시성-인수-테스트-t01-t02)

**Phase 1 완료 전에 P2 두 건을 보완한다.** P3 두 건은 선택 사항이며 JSON 파싱 개선은 두 번째 P2와 함께 적용하는 것을 권장한다. 수정 대상은 [PaymentConcurrencyAcceptanceTest.java](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java)다.

## 리뷰 당시 검증 결과

`--rerun-tasks`로 인수 테스트 5개를 5회 연속 실행해 25건 모두 통과했다. 아래 P2는 현재 검증식이 놓칠 수 있는 오류다. 실행 중 주문 연결 오류나 잘못된 상태 응답이 관측된 것은 아니다. 전체 clean build와 로컬 Docker Compose·curl 확인은 이번 리뷰에서 실행하지 않았다.

실제 HTTP 서버와 MySQL, 20개 작업의 동시 출발, 최초 멱등 조회 직후의 배리어와 통과 횟수 검증, 승인 호출 정지 및 finally 해제, 대기 시간 제한은 유지한다.

## Claude Code 구현 체크리스트

### P2 · 승자와 패자 주문별 결제 연결 검증

[sameKeyDifferentOrdersRace](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java#L257)는 두 주문의 active_payment_id 중 하나가 null이고 다른 하나가 승자 결제 ID인지 확인한다. O-7101이 201을 받았는데 O-7102에만 결제 ID가 연결돼도 현재 검증을 통과한다.

- [x] 각 요청의 orderRef와 응답을 대응시킨다. 현재 fireConcurrently는 Future를 제출 순서대로 읽으므로 요청 목록과 응답 목록의 같은 인덱스를 사용할 수 있다. 어느 주문이 먼저 성공할지는 가정하지 않는다.
- [x] 201 응답의 paymentId가 존재하고 양의 정수인지 확인한다. orders를 channel과 order_ref로 조회해 승자 행의 active_payment_id는 해당 ID와 같고, 409를 받은 패자 행의 값은 SQL NULL인지 검증한다. 주문 행 자체가 누락돼도 실패해야 한다.
- [x] 승자 ID로 payment를 조회해 order_ref가 201을 받은 주문과 일치하는지 확인한다. 기존 409 오류 코드, 배리어 통과 2회, DB 행 수와 결제사 호출 횟수 검증을 유지한다.

### P2 · 승인 대기 중과 완료 후의 최상위 결제 상태 및 ID 검증

[replayAndConflictDuringAuthorization](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java#L293)의 본문 문자열 검색은 최상위 status가 UNKNOWN이어도 legs[0].status가 PROCESSING이면 통과한다. 두 응답 모두 paymentId가 누락되면 기존 동등성 비교도 통과한다.

- [x] 승인 정지 중 같은 키의 재요청에서 HTTP 202, 최상위 status가 PROCESSING, 최상위 paymentId가 양의 정수임을 검증한다.
- [x] 다른 키의 409 ORDER_ALREADY_HAS_ACTIVE_PAYMENT 검증을 유지한다. 승인 재개 후 최초 요청에서 HTTP 201, 최상위 status가 PAID, 최상위 paymentId가 양의 정수이며 재요청 ID와 같음을 확인한다.
- [x] 결제사 승인 호출 1회, 승인 1건, 결제 1행 검증을 유지한다.

### P3 · Reply의 정규식 파싱 교체 (선택)

- [x] [Reply](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java#L53)에서 Spring이 제공하는 Jackson ObjectMapper로 본문을 한 번 파싱한다. 최상위 paymentId, status, code를 필요한 응답에서만 읽고 필드 누락이나 타입 불일치가 테스트 실패로 드러나게 한다. 오류 응답에는 paymentId를 요구하지 않는다.

### P3 · T02의 패자 데이터 잔존 여부 검증 (선택)

- [x] [T02](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java#L324)의 기존 201 한 건, 409 열아홉 건, 승인 한 건 검증을 유지한다. payment 외에 payment_leg, payment_attempt, payment_entry, idempotency_request도 각각 한 행인지 확인한다.

## 수정 후 완료 확인

저장소 루트에서 실행한다. 반복 중 한 번이라도 실패하면 해당 실행의 로그를 보존하고 원인을 조사한다.

```sh
for i in 1 2 3 4 5; do
  ./gradlew :test --tests '*PaymentConcurrencyAcceptanceTest' --rerun-tasks -q || break
done
./gradlew clean build
```

- [x] 수정 후 5회 모두 실행되어 총 25건이 통과했는지 확인한다. 전체 빌드 결과도 별도로 기록한다.
- [x] Phase 1 완료 확인 시 Task 7 계획의 Step 4에 따라 로컬 주문으로 POST /v1/payments를 호출해 201과 PAID를 확인한다. 확인을 위해 시작한 앱과 컨테이너를 정리한다.

실제로 검증한 항목만 체크하고 변경 내역, 실행 결과, 미실행 또는 이월한 항목을 문서 하단에 기록한다.

## 반영 결과

2026-12-17 커밋 `8bab934`에서 P2 2건과 P3 2건을 모두 반영했다. 바꾼 파일은 [PaymentConcurrencyAcceptanceTest.java](../../../src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java) 하나이고 앱 코드는 바꾸지 않았다.

- **P3 응답 파싱**: `post()`에서 Spring이 주입하는 `JsonMapper`로 본문을 한 번 파싱한다.
  - `paymentId()`, `paymentStatus()`, `code()`는 필요한 응답에서만 최상위 필드를 읽는다.
  - paymentId는 `isIntegralNumber() && canConvertToLong()`를 확인한 뒤 양수인지 검사한다. 누락, 문자열, 소수, null, 0, 음수는 모두 실패한다.
  - 오류 응답에는 paymentId를 요구하지 않는다.
- **P2 경합 주문 연결** (`sameKeyDifferentOrdersRace`):
  - `fireConcurrently`가 제출 순서대로 결과를 모은다. 그래서 요청 목록과 같은 인덱스로 orderRef와 응답을 짝지었고, 어느 주문이 이길지는 가정하지 않는다.
  - 다음을 확인한다.
    - 승자 paymentId가 양의 정수다.
    - 승자 주문 행의 `active_payment_id`가 그 ID와 같다.
    - 409를 받은 패자 주문 행은 SQL NULL이다.
    - 주문 행이 없으면 테스트가 실패한다.
    - `payment(승자 ID).order_ref`가 승자 orderRef와 같다.
  - 배리어 통과 2회가 왜 증명이 되는지 주석으로 남겼다. 재조회가 빈 결과였다면 세 번째 배리어 대기가 시간 초과됐을 것이다. 따라서 통과 2회는 패자의 재조회가 커밋된 행을 실제로 읽었다는 뜻이다.
- **P2 승인 대기 중과 완료 후** (`replayAndConflictDuringAuthorization`):
  - 정지 중 같은 키 재요청은 202, 최상위 status PROCESSING, 최상위 paymentId 양의 정수다.
  - 다른 키는 409 `ORDER_ALREADY_HAS_ACTIVE_PAYMENT`다.
  - 정지를 풀면 최초 요청이 201, 최상위 status PAID를 받고, ID는 재요청의 ID와 같다.
- **P3 T02**: 기존 201 1건, 409 19건, 승인 1건에 더해 `payment_leg`, `payment_attempt`, `payment_entry`, `idempotency_request`가 각각 1행인지 확인한다.
- **유지한 것**: 실제 HTTP와 MySQL, 20개 작업 동시 출발, 최초 멱등 조회 직후 배리어, 승인 정지와 finally 해제, 모든 대기의 시간 제한, 기존 행 수와 결제사 호출 수 검증.
- **재리뷰**: 범위를 좁힌 재리뷰에서 4건 모두 반영됐고 새 결함은 없었다. 이전 단언 중 약해진 것도 없었다. 주문별 연결 검증은 이전의 집합 비교보다 엄격해졌다.

### 실행 결과

| 확인 | 결과 |
|---|---|
| 인수 테스트 5회 반복(`--rerun-tasks`) | 1~5회차 모두 통과, 25/25 |
| `./gradlew clean build` | BUILD SUCCESSFUL |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 122/122 (루트 112, mock-gateway 10) |
| Step 4 로컬 실행 | 포트 3306, 8091, 8080이 비어 있었다. `docker compose up -d --build` 뒤 local 프로필로 `bootRun`을 띄우고 `orders` 행을 넣었다. `POST /v1/payments`가 201 PAID를 반환했다. 시작한 bootRun 프로세스만 종료하고 `docker compose down`(볼륨 유지)으로 정리했다 |

### 이월 사항

- compose MySQL 볼륨(`mysql-data`)에 Step 4 확인용 주문 `LOCAL-1`과 결제 행이 남아 있다. 볼륨을 지우지 않았기 때문이다. 다음 로컬 확인에서는 다른 orderRef를 쓰거나 볼륨을 초기화한다.
- 테스트 보조 SQL 일부가 문자열을 이어 붙여 만들어진다. 입력이 테스트 상수뿐이라 위험은 없다. 최종 리뷰에서 정리 여부를 판단한다.
- 내부 리뷰에서 이월한 항목:
  - 테스트 `HttpClient`를 닫지 않고, `HTTP_1_1`로 고정하지 않았다.
  - import 순서와 정규화된 이름 사용 정리가 남아 있다.

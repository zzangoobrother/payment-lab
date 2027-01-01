# 명세 기준과 확정 결정

> 이 문서의 README "X"는 Phase 5e(2026-12-28)부터 [docs/operations.md](../operations.md)의 "X" 절이다. 절 이름 없이 README라고만 쓴 운영 절차도 그 문서에 있다. 설계서와 계획서도 같다.

## 원본 명세

- 문서: `온·오프라인 통합 결제 플랫폼 아키텍처 제안서` v1.0 (2026.12, 20쪽)
- 위치: 작성자가 따로 보관하는 PDF다(약 30MB라 저장소에 넣지 않는다)
- 주의: 이 PDF는 텍스트를 추출하면 숫자가 빠진다(`I-01` → `I‑`, `/v1` → `/v`). 숫자는 페이지를 렌더링해서 확인하고, 구현에 쓰는 값은 아래에 옮겨 둔다.

## 구현에 쓰는 명세 수치 (페이지 렌더링으로 확인)

| 항목 | 값 | 쪽 |
|---|---|---|
| 불변식 | I-01 \~ I-06 | p.4 |
| API 경로 접두사 | `/v1` | p.6 |
| 결제사 호출 timeout | connect 300ms, read 2s | p.10 |
| 결제사 경로별 동시 호출(bulkhead) | 20 | p.10 |
| 복구 조회 간격 | 5초 → 15초 → 1분 → 5분(상한), 30분 초과 시 운영자 알림. Phase 5d부터 간격은 그대로 두고, 결제사가 살아나면 응답 없음으로 밀린 조회를 앞당긴다 | p.9 |
| 성능 1차 목표 | Mock 응답 100ms 조건에서 정상 결제 API p95 500ms 이하 | p.17 |
| 부하 단계 | 10 / 50 / 100 TPS | p.17 |
| 시각 저장 | UTC `DATETIME(6)`, 영업일은 Asia/Seoul 날짜 | p.5 |
| 테스트 시나리오 | T01 \~ T11 | p.18 |

### 불변식 (p.4 원문)

- I-01 결제 요청 금액 = 모든 Leg 금액 합계. 모든 금액은 양수 KRW 정수.
- I-02 PAID 확정 시 모든 Leg 승인/사용 확정 및 순승인 합계 = 주문 총 결제액.
- I-03 각 Leg 누적 취소액 ≤ 확정 승인액. CANCELED면 순결제액 = 0.
- I-04 포인트 총 잔액 = 확정 원장 합계, 사용 가능 = 총 잔액 − 예약 잔액 ≥ 0.
- I-05 동일 명령·외부 참조는 내부 원장에 최대 1회 반영. UNKNOWN은 신규 승인 근거가 아니다.
- I-06 정산 확정 스냅샷과 전표는 수정하지 않는다. 후속 변화는 별도 조정으로 기록.

## 확정 결정 (2026-12-14, PDF와 다르거나 PDF가 정하지 않은 부분)

### 기술 스택
- Spring Boot 4.2.0 (PDF는 3.x), MySQL 9.7 LTS (PDF는 8.x), Java 21, Gradle Kotlin DSL

### HTTP 응답 코드 (PDF p.6 보완)

| 상황 | 코드 |
|---|---|
| 결제 생성, 결과가 최종 상태(PAID/FAILED) | 201 |
| 결제 생성, 결과가 비최종 상태(PROCESSING/UNKNOWN/RECOVERING) | 202 |
| 같은 Idempotency-Key 재요청 | 현재 상태가 최종이면 200, 비최종이면 202 |
| 같은 Idempotency-Key에 다른 내용 | 409 |
| 취소(`POST /v1/payments/{id}/cancel`), 이 취소가 완료됐거나, 본문 없는 요청이 이미 CANCELED인 결제를 만남. 결제는 전액 취소면 CANCELED, 부분 취소면 PAID이며, 그사이 다음 취소가 시작됐으면 CANCELING일 수 있다(Phase 6b) | 200 |
| 취소, 처리 중(CANCELING): 결제사 미확정(`Unknown`·금액 불일치), 같은 대상의 진행 중인 취소를 만남(Phase 6b부터 다른 대상이면 409 `CANCEL_IN_PROGRESS`) | 202 |
| 취소, 결제사가 거절(`Rejected`). 같은 키 재요청의 취소 건이 거절·미처리로 닫혔을 때도 같다(다시 취소하려면 새 키. 취소 건이 없는 V15 이전의 키는 지금의 결제 상태로 답한다) | 422 `CANCEL_REJECTED` (본문에 결제사 거절 코드는 넣지 않는다) |
| 취소, PROCESSING·UNKNOWN·RECOVERING·FAILED 결제 (PDF "미확정 결제에 대한 취소 409") | 409 `PAYMENT_NOT_CANCELABLE` |
| 취소, 포인트 단독 결제(결제사 호출 없이 한 트랜잭션에서 복원, Phase 3) | 200. 전액 취소면 CANCELED, 부분 취소면 PAID |
| 결제 생성, 포인트 부족(계정 없음, 사용 가능 잔액 부족, 유효 Lot 가용액 부족). 결제·멱등 행을 만들지 않아 같은 키로 재시도할 수 있다(Phase 3) | 422 `INSUFFICIENT_POINTS` |
| 취소, 같은 Idempotency-Key에 다른 paymentId | 409 `IDEMPOTENCY_KEY_REUSED` |
| 결제 API, 신원이 없거나 틀림(Phase 5a) | 401 `UNAUTHENTICATED` |
| 취소, 품목을 고를 수 없는 결제 / 다른 취소가 진행 중 / 이미 취소한 품목(Phase 6b) | 409 `PARTIAL_CANCEL_NOT_SUPPORTED` / `CANCEL_IN_PROGRESS` / `ITEM_ALREADY_CANCELED` |
| 취소, 결제에 없는 품목 / 대상의 낼 금액이 0(Phase 6b) | 422 `UNKNOWN_ITEM` / `NOTHING_TO_CANCEL` |
| 결제 생성, 호출자의 주문이 아니거나 호출자의 채널이 아님(Phase 5a) | 404 `ORDER_NOT_FOUND` (없는 주문과 같은 본문) |
| 조회·취소, 호출자의 결제가 아님(Phase 5a) | 404 `PAYMENT_NOT_FOUND` (없는 결제와 같은 본문) |

위 표는 결제 API다. Phase 3에서 더한 운영 API(`/v1/ops/**`) 응답은 다음과 같다.

| 상황 | 코드 |
|---|---|
| 운영 재시도, 보상 취소 전송 작업 또는 Attempt가 종료된 작업. PARKED이거나 유효한 lease가 없는 PENDING일 때(DONE은 `TASK_DONE`, 유효한 lease가 있는 PENDING은 `TASK_IN_PROGRESS`가 먼저다) | 409 `OPS_RETRY_NOT_ALLOWED` |
| 포인트 적립, 신규 / 같은 `earnRef` 같은 내용의 재전송 | 201 / 200 |
| 포인트 적립, 같은 `earnRef` 다른 내용 | 409 `EARN_REF_CONFLICT` |
| 포인트 적립, 잔액이 `long` 범위를 넘음 | 422 `POINT_BALANCE_LIMIT_EXCEEDED` |
| 포인트 적립·조회, 형식 오류·0 이하 회원 ID·신규 적립의 과거 만료 시각 | 400 `INVALID_REQUEST` |
| 정산 작업·업로드, 배타 관계인 정산 작업이 실행 중(Phase 4a). Phase 4c부터 이슈 수동 종결(대사 실행 중)과 마감 회차 포기(마감 실행 중)도 같다 | 409 `SETTLEMENT_JOB_RUNNING` |
| 정산 작업, 결제사에서 원천 파일을 받지 못함(Phase 4a) | 502 `SETTLEMENT_SOURCE_UNAVAILABLE` |
| 원천 파일 검증 실패, 업로드·내려받기 모두. 본문 `reason`에 거부 사유(Phase 4a) | 400 `SOURCE_FILE_REJECTED` |
| 이슈 조회, 없는 이슈 ID(Phase 4a) | 404 `ISSUE_NOT_FOUND` |
| 지급 그룹 상세 조회, 없는 그룹(Phase 4b) | 404 `PAYOUT_GROUP_NOT_FOUND` |
| 정산 작업·업로드, 끝나지 않은(`PREPARED`) 마감 회차가 있음. 그 영업일의 마감만 시작할 수 있다(Phase 4c) | 409 `SETTLEMENT_CLOSE_IN_PROGRESS` |
| 마감, 선행 조건을 채우지 못함. 본문 `unmet`에 채우지 못한 조건의 이름(Phase 4c) | 409 `SETTLEMENT_CLOSE_NOT_READY` |
| 마감 회차 조회·포기, 없는 회차(Phase 4c) | 404 `SETTLEMENT_CLOSE_NOT_FOUND` |
| 마감 회차 포기, `PREPARED`가 아닌 회차(Phase 4c) | 409 `SETTLEMENT_CLOSE_NOT_ABORTABLE` |
| 확정 항목 조회·조정 기록, 확정한 그룹 항목이나 그 구성 거래가 없음(Phase 4c) | 404 `SETTLEMENT_ITEM_NOT_FOUND` |
| 조정 기록, 신규 / 같은 `adjustmentRef` 같은 내용의 재전송(Phase 4c) | 201 / 200 |
| 조정 기록, 같은 `adjustmentRef` 다른 내용(Phase 4c) | 409 `ADJUSTMENT_REF_CONFLICT` |
| 이슈 수동 종결에 적은 조정 참조가 없음(Phase 4c) | 404 `ADJUSTMENT_NOT_FOUND` |
| 이슈 수동 종결, `OPEN`이 아닌 이슈(Phase 4c) | 409 `ISSUE_NOT_OPEN` |
| 수수료 정책 등록, 신규 / 같은 버전 같은 내용의 재전송(Phase 4c) | 201 / 200 |
| 수수료 정책 등록, 같은 버전 다른 적용 시작일이나 요율(Phase 4c) | 409 `FEE_POLICY_VERSION_CONFLICT` |
| 정산 작업 실행, `async: true`. 시작만 하고 결과는 실행 기록으로 본다(Phase 4d) | 202 |
| 정산 작업·업로드·재검증, 실행이 중단 처리된 것을 쓰기가 알아채 끝내지 못함. 본문 `runId`(Phase 4d, 그 전에는 500) | 409 `SETTLEMENT_RUN_LOST` |
| 청구 작업, 결제사가 연속으로 응답하지 않아 멈춤(Phase 4d) | 502 `SETTLEMENT_PROVIDER_UNRESPONSIVE` |
| 비동기 실행의 여유가 없음. 실행 기록을 만들지 않는다(Phase 4d) | 503 `SETTLEMENT_ASYNC_BUSY` |
| 이미 `LOADED`인 원천 파일의 재검증(Phase 4d) | 409 `SOURCE_FILE_ALREADY_LOADED` |
| 재검증, 없는 원천 파일(Phase 4d) | 404 `SOURCE_FILE_NOT_FOUND` |
| 실행 기록 조회, 없는 실행 ID(Phase 4d) | 404 `SETTLEMENT_JOB_RUN_NOT_FOUND` |
| 일별 체인 영업일 조회, 행이 없는 영업일(Phase 4d) | 404 `SCHEDULE_DAY_NOT_FOUND` |

### 테스트 시나리오 T08 분할 (PDF p.19 보완)
- T08a 카드 단독 결제의 취소 응답 유실 → CANCELING, 조회 후 CANCELED. Phase 2.
- T08b 복합결제의 취소 응답 유실 → 조회 후 CANCELED, 포인트 복원 정확히 1회. Phase 3에서 검증했다(`PointAcceptanceTest.t08bLostCancelResponseRestoresExactlyOnce`).

### Phase 1 구현 결정 (Phase 1 계획 작성 시 확정)
- Mock Gateway는 별도 Gradle 서브프로젝트 `mock-gateway`(패키지 `com.mockpg`)로 만들고, 테스트에서는 Testcontainers 컨테이너로 띄운다. PDF p.3·p.16 "별도 프로세스/컨테이너, 외부 호출은 mock만 사용"을 따른다.
- 결제사 응답은 본문에 명시된 `APPROVED`/`DECLINED`만 확정 결과로 본다. timeout, 연결 실패, 모든 4xx/5xx, 해석할 수 없는 본문은 UNKNOWN이다 (PDF p.6 "4xx/5xx만으로 외부 승인 실패를 확정하지 않는다").
- 멱등성 범위(`client_scope`)는 인증이 생기기 전까지 `channel` 값을 쓴다. (5a에서 해소: 회원은 `ONLINE:{memberId}`, POS는 `POS`.)
- 멱등성 payload 해시에는 `authToken`을 넣지 않는다. 같은 결제 의도를 토큰만 바꿔 재시도해도 같은 요청으로 본다.
- 결제 준비(TX1)와 결과 반영(TX2) 트랜잭션은 `READ_COMMITTED` 격리 수준을 쓴다. 주문 행 잠금 뒤에 다른 트랜잭션이 커밋한 멱등성 행을 바로 보기 위해서다.
- 주문 Stub 테이블 이름은 `orders`다 (`order`는 MySQL 예약어).
- 금액은 값 타입 `Money`(내부 `long`, 원 단위, 0 이상)로 다룬다. PDF p.5·p.14의 "KRW 금액은 정수(BIGINT), 비율은 BigDecimal"을 따르되, 금액과 ID를 섞어 쓰는 실수를 컴파일 단계에서 막기 위해 `long`을 감쌌다. DB는 `BIGINT` 그대로이고 JPA `AttributeConverter`로 매핑한다. `BigDecimal`은 Phase 4 수수료처럼 비율을 곱하는 계산에만 쓰고, 결과는 정책에 정한 반올림으로 다시 `Money`가 된다. 음수가 필요한 값(대사 차이 등)은 Phase 4에서 별도 타입으로 정한다.
- 주문에 결제가 FAILED로 끝났으면 새 결제를 허용하고, 그 외 상태의 결제가 있으면 409로 막는다.

### Phase 1 리뷰 반영 (2026-12-14)

- Mock 승인 ID는 `<providerId>-<UUID>`로 발급한다. 재시작 뒤에도 MySQL 원장과 충돌하지 않도록 한다. Mock의 요청별 결과는 프로세스 수명 동안만 유지하며 Phase 2 복구 테스트 전에 영속화한다.
- 승인 응답은 HTTP 200, 요청 ID 일치, 상태별 필수 필드 검증을 모두 통과해야 확정한다. APPROVED에는 1~64자의 공백이 아닌 extTxId, DECLINED에는 공백이 아닌 declineCode가 필요하다.
- 주문 참조, 멱등 키, 외부 요청·거래 ID, 원장 참조는 대소문자를 구분한다. 멱등 키 유니크 제약 위반만 TX1 롤백 후 별도로 재조회한다.
- SENDING의 초기 lease는 10초로 정한다(프로젝트 선택값). 만료된 SENDING은 Phase 2에서 원 결제사 조회 대상이다. 만료만으로 재승인하지 않는다.
- Payment와 Leg는 단일 JOIN 조회로 같은 시점의 상태를 반환한다. PAID 전이 전에 활성 시도, 소속, 승인 상태와 원장 금액을 검증한다.

### Task 2 리뷰 반영 (2026-12-14, `docs/superpowers/reviews/2026-12-14-phase1-task2-review.md`)

- 원장 참조(`source_ref`)는 도메인이 성공한 승인 시도에서만 만든다(`provider + ":" + extTxId`). 호출자가 지정할 수 없다. I-05의 `U(source_ref)` 방어는 같은 외부 거래가 항상 같은 문자열을 만들 때만 작동하기 때문이다.
- 승인 시도의 extTxId는 도메인에서도 1~64자, 공백 불가로 검증한다(어댑터 검증과 이중 방어). UNKNOWN 전이에는 다음 조회 시각이 필수이고, DB CHECK로도 막는다.
- Phase 1에서 Leg의 활성 승인 시도는 최초 1회만 지정한다. Phase 2에서 다른 경로 재시도를 만들 때 교체 조건을 다시 정한다.
- Leg·승인 시도·주문 금액은 도메인에서도 0원을 거부한다(DB `CHECK (amount > 0)`과 일치).

### Task 3 리뷰 반영 (2026-12-15, `docs/superpowers/reviews/2026-12-15-phase1-task3-review.md`)

- 제약 위반 예외 형식(MySQL 9.7 + Hibernate 7에서 실행 확인): JPA 저장 중 중복은 Spring `DataIntegrityViolationException` → `org.hibernate.exception.ConstraintViolationException` → `SQLIntegrityConstraintViolationException`(오류 코드 1062, SQLState 23000) 체인으로 올라온다. `getConstraintName()`은 `idempotency_request.uk_idempotency_scope_operation_key`처럼 테이블 접두사를 붙여 돌려준다.
- Task 5의 멱등 충돌 판별은 예외 체인에서 Hibernate `ConstraintViolationException`을 찾아, 제약 이름이 `uk_idempotency_scope_operation_key`와 같거나 `.uk_idempotency_scope_operation_key`로 끝날 때만 재조회한다. 다른 제약 위반은 그대로 전파한다.
- MySQL CHECK 위반(오류 3819)은 `DataIntegrityViolationException`이 아니라 `UncategorizedSQLException`으로 올라온다. 경쟁 상황이 아니라 프로그래밍 오류이므로 잡아서 재시도하지 않는다.

### Task 4 리뷰 반영 (2026-12-15, `docs/superpowers/reviews/2026-12-15-phase1-task4-review.md`)

결제사 응답 확정 계약을 아래처럼 강화한다. 하나라도 어기면 확정하지 않고 사유를 붙인 Unknown이다. 잘못된 Approved는 근거 없는 원장 기록으로, 잘못된 Declined는 FAILED 후 다른 키 재결제(이중 승인)로 이어지기 때문이다.

- 응답은 Spring 메시지 변환기에 맡기지 않는다. 상태 코드, Content-Type, 본문 문자열을 그대로 받아 어댑터가 직접 검증한다.
- JSON은 중복 키를 거부하는 전용 파서로 읽는다. `requestId`, `status`, `extTxId`, `declineCode`는 값이 있으면 반드시 JSON 문자열이어야 한다(숫자·불리언을 문자열로 강제 변환하지 않는다).
- APPROVED에 null이 아닌 `declineCode`가 있거나 DECLINED에 null이 아닌 `extTxId`가 있으면 상충 응답으로 Unknown이다. 반대 필드가 null이거나 없는 응답만 확정한다(Mock Gateway 계약도 반대 필드를 null로 보낸다).
- Unknown 사유 코드:

| 사유 | 조건 |
|---|---|
| `RESPONSE_TIMEOUT` | 응답을 기다리다 시간 초과(연결 타임아웃은 제외). Phase 5b에서 더함 |
| `COMMUNICATION_ERROR` | 그 밖의 전송 오류(연결 실패, 연결 타임아웃, 응답 헤더를 받은 뒤 본문이 멈춘 경우 등) |
| `UNEXPECTED_HTTP_STATUS` | 200이 아닌 모든 상태(3xx·4xx·5xx·201 등) |
| `INVALID_CONTENT_TYPE` | Content-Type이 없거나 해석할 수 없거나 JSON이 아님 |
| `INVALID_ENCODING` | 본문이 올바른 UTF-8이 아님(잘못된 바이트를 대체 문자로 바꾸지 않고 거부) |
| `EMPTY_BODY` | 본문이 비어 있음 |
| `MALFORMED_BODY` | JSON이 아니거나 객체가 아니거나 중복 키가 있음 |
| `INVALID_FIELD_TYPE` | 위 네 필드 중 하나가 문자열이 아닌 값, 또는 (조회 응답) amount가 숫자가 아닌 값 |
| `REQUEST_ID_MISMATCH` | requestId 누락 또는 요청 ID와 정확히 일치하지 않음 |
| `UNKNOWN_STATUS_VALUE` | status가 없거나 허용 값이 아님(승인: APPROVED·DECLINED, 조회: APPROVED·DECLINED·NOT_FOUND·NOT_FOUND_FINAL·PENDING, 취소 응답: CANCELED·REJECTED, 취소 조회: CANCELED·REJECTED·NOT_FOUND·NOT_FOUND_FINAL·PENDING·CONFLICT) |
| `INVALID_EXT_TX_ID` | APPROVED인데 extTxId가 없거나 공백이거나 64자 초과 |
| `INVALID_DECLINE_CODE` | DECLINED인데 declineCode가 없거나 공백. 취소 응답·취소 조회의 REJECTED인데 rejectCode가 없거나 공백인 경우도 포함 |
| `CONFLICTING_RESULT_FIELDS` | 승인·거절 근거가 함께 있음 |
| `INVALID_AMOUNT` | (조회 응답, 취소 응답, 취소 조회) APPROVED·DECLINED·CANCELED·REJECTED인데 amount가 없거나 null이거나, 정수가 아닌 JSON 숫자(80000.5·80000.0)·0 이하·long 범위 밖 |
| `RESPONSE_TOO_LARGE` | 응답 본문이 16KiB(`MAX_RESPONSE_BYTES`)를 초과함. 상한+1바이트까지만 읽고 파싱하지 않는다(정확히 16KiB는 허용) |

- 사유 우선순위(승인·조회 공통): `RESPONSE_TOO_LARGE` → `UNEXPECTED_HTTP_STATUS` → `INVALID_CONTENT_TYPE` → `INVALID_ENCODING` → `EMPTY_BODY` → `MALFORMED_BODY` → 필드 타입·requestId·status별 검증. 본문이 상한을 넘으면 HTTP 상태나 Content-Type과 무관하게 `RESPONSE_TOO_LARGE`다. 초과를 확인하면 응답 본문 스트림을 즉시 닫아, 남은 본문을 읽어 비우느라 서버가 보내는 만큼(또는 read timeout까지) 기다리지 않는다.
- 조회 API(`inquire`)도 같은 사유 코드를 쓰되 `Unknown`이 아니라 `Failed(<사유>)`로 반환한다(조회 실패 → 미확정 유지). 조회 전용 규칙: amount가 숫자가 아닌 값(문자열·불리언·객체)이면 `INVALID_FIELD_TYPE`, 숫자지만 양의 정수가 아니면 `INVALID_AMOUNT`다. NOT_FOUND·NOT_FOUND_FINAL·PENDING에 null이 아닌 extTxId·declineCode·amount가 있으면 `CONFLICTING_RESULT_FIELDS`다. 필드가 없는 것과 JSON null은 같게 취급한다.

- 취소(`cancel`)·취소 조회(`inquireCancellation`)도 같은 사유 코드를 재사용한다(새 코드 없음). 취소는 `Unknown`, 취소 조회는 `Failed`로 반환한다. 요청 ID 필드는 `cancelRequestId`이며 `cancelRequestId`·`status`·`cancelExtTxId`·`rejectCode`가 문자열이 아니면 `INVALID_FIELD_TYPE`이다. 상태별 규칙: `CANCELED`는 비어 있지 않은(64자 이하) `cancelExtTxId`(`INVALID_EXT_TX_ID`)와 양의 정수 `amount`, `REJECTED`는 비어 있지 않은 `rejectCode`(`INVALID_DECLINE_CODE`)와 양의 정수 `amount`가 필수이며 반대 근거 필드가 있으면 `CONFLICTING_RESULT_FIELDS`다. 취소 조회의 `NOT_FOUND`·`NOT_FOUND_FINAL`·`PENDING`·`CONFLICT`에 null이 아닌 `cancelExtTxId`·`rejectCode`·`amount`가 있으면 `CONFLICTING_RESULT_FIELDS`다(2a 조회와 같은 규칙). 취소 응답에서 200 본문의 상태가 `CANCELED`·`REJECTED`가 아니면 `UNKNOWN_STATUS_VALUE`이며, 202·409·410·503·400은 `UNEXPECTED_HTTP_STATUS`다.

- 미등록 결제사 같은 설정 오류와 어댑터 내부 버그는 계속 예외로 전파한다. Content-Type 해석 오류처럼 응답 내용에서 비롯된 예외만 Unknown으로 좁게 처리한다. 로그에는 요청 ID, 사유, 예외 타입만 남기고 응답 본문과 예외 메시지는 남기지 않는다.

### Phase 1 최종 리뷰 반영 (2026-12-17)

- **P-1 TX1 이후 예외 처리**: TX1 커밋 후 결제사 호출 또는 TX2에서 런타임 예외가 발생하면 현재 결제 상태를 재조회한다. 조회에 성공하면 기존 HTTP 상태 코드 정책을 적용한다. 신규 결제가 비최종 상태이면 202, 이미 최종 상태로 커밋됐다면 201을 반환한다. DB 장애 등으로 재조회까지 실패하면 5xx가 발생할 수 있다. 운영 로그에는 paymentId·attemptId·예외 타입만 남기고 예외 메시지·스택은 남기지 않는다(메시지에 요청 값이 섞일 수 있다). lease가 만료된 SENDING은 Phase 2 복구가 처리한다. `Error`는 잡지 않는다.
- **P-2 UNKNOWN→FAILED 전이**: 도메인의 `Payment.markFailed`, `PaymentLeg.fail`, `PaymentAttempt.markRejected`는 Phase 1에서 UNKNOWN 상태에서 도달할 수 없다(결제사의 명시적 DECLINED만 PROCESSING에서 FAILED로 보낸다). Phase 2에서는 "원 결제사 조회로 거절이 확정될 때만" 허용하도록 시그니처에 근거 인자를 추가해 바꾼다.
- **M-6 FK 없는 컬럼**: `idempotency_request.payment_id`와 `orders.active_payment_id`에는 FK를 두지 않았다. 계획서의 테이블 정의가 두 컬럼을 FK 없는 `BIGINT`로 정했고 별도 사유는 기록돼 있지 않다. Phase 1에서는 FK 없이 애플리케이션이 일관성을 보장한다. 2a V3에서도 추가하지 않고 2b 이후로 이월한다(아래 "Phase 2a 복구 결정" 참고).
- **기동 시 설정 검증**: Phase 2c에서 `default-provider` 설정은 제거됐다. 대신 활성 라우팅 정책이 가리키는 모든 결제사가 `providers`에 설정돼 있어야 기동한다(`RoutePolicyLoader` 검증. TX1 커밋 뒤에야 실패해 SENDING Attempt가 남는 것을 막는다).
- **입력 길이 상한**: `orderRef` 64자(`orders.order_ref`와 동일), `authToken` 512자(Mock Gateway는 길이를 제한하지 않아 정한 값).
- **Phase 2 착수 조건**
  - `payment_attempt (status, lease_until)` 인덱스를 V3로 추가한다(복구 대상 조회용).
  - 결제사 응답 본문 크기 상한을 둔다.
  - 복구 작업자는 TX2와 같은 Payment→Leg→Attempt 락 순서와 SENDING/UNKNOWN 상태 검사를 사용한다.

### Phase 2a 복구 결정 (2026-12-19)

설계 문서: `docs/superpowers/specs/2026-12-18-phase2a-recovery-design.md`

- **계약 버전**: `payment_attempt.gateway_contract`는 `LEGACY`(V3 적용 전에 있던 Attempt, 컬럼 기본값)와 `WINDOWED`(V3 이후 TX1이 명시)로 나눈다. `NOT_FOUND_FINAL`은 `WINDOWED`에서만 확정 미처리(NOT_SENT, FAILED, 근거 `CONFIRMED_NOT_PROCESSED`)이고, `LEGACY`에서는 미확정을 유지하며 `last_outcome = LEGACY_NOT_FOUND_FINAL`로 남긴다. Phase 1 Mock은 기록을 메모리에만 둬서, 재시작 뒤 새 DB에 기록이 없다는 사실이 승인이 없었다는 증거가 아니기 때문이다. 기존 데이터는 보존하고 V3가 기존 SENDING/UNKNOWN Attempt에 작업만 만든다. 배포는 중단 배포다(README "배포 순서").
- **유효 기한과 만료 경계**: Mock `authorization-window`(기본 5분)가 유효 기한이다. 만료 조건은 `now - requestedAt > window`이므로 정확히 기한과 같은 시각은 유효하고 1μs 뒤부터 만료다. 승인과 조회가 같은 `requestedAt`(TX1이 마이크로초로 절삭해 저장한 Attempt `created_at`)과 Mock 시계를 쓴다. 승인 요청은 requestId 행 하나로 판정하며 **이미 저장된 판정이 우선**한다. 동시 요청은 먼저 저장된 판정을 재사용한다(Task 8 Codex 리뷰 L-3).

  | 승인 요청의 조건 | 응답과 저장 동작 |
  |---|---|
  | 만료, 기존 행 없음 | 410 `AUTHORIZATION_WINDOW_EXPIRED`, `NOT_PROCESSED` 저장 |
  | 만료, 기존 APPROVED·DECLINED와 같은 금액 | 200, 기존 판정 반환(새로 저장하지 않음) |
  | 만료, 기존 APPROVED·DECLINED와 다른 금액 | 409 `REQUEST_ID_CONFLICT`, 기존 판정 유지 |
  | 기존 `NOT_PROCESSED`(만료 여부·금액 무관) | 410, 기존 판정 유지. 조회가 먼저 미처리를 확정했다면 기한 안의 요청도 처리하지 않는다 |
- **Mock 판정 원자성**: 판정은 `mockpg.mock_authorization`의 requestId 행 하나로 확정한다(`APPROVED`/`DECLINED`/`NOT_PROCESSED`). 기한 밖 승인과 기한 밖 조회는 `NOT_PROCESSED` 행을 넣고, 유일 제약에 걸리면 먼저 들어간 행을 다시 읽어 답한다. 그래서 승인과 조회가 경계에서 경합해도 "조회는 확정 미처리, 승인은 APPROVED"가 나오지 않는다. 기한 안에 행이 없으면 아무것도 쓰지 않는다(`NOT_FOUND`). Mock 재시작 뒤에도 같은 DB의 기록으로 조회에 답한다(`MockRestartAcceptanceTest`).
- **금액 대조**: 조회의 `APPROVED`/`DECLINED`는 원 요청 금액을 싣고, 작업자가 잠근 Attempt 금액과 비교한다. 다르면 아무것도 확정하지 않고 UNKNOWN을 유지하며 `last_outcome = AMOUNT_MISMATCH`로 기록한다. 같은 requestId에 다른 금액이면 Mock이 409를 주는데, extTxId만 믿으면 결제사에만 있는 다른 금액의 거래를 이 결제로 기록할 수 있기 때문이다. WARN은 다른 값에서 이 값으로 바뀔 때마다 한 번 남기고(정책 B), 금액과 extTxId는 로그에 넣지 않는다. 작업 생애 최초 1회만 남기려면 영속 필드가 필요해 택하지 않았다.
- **조회 사유 코드**: 조회 응답 검증은 승인 응답과 같은 엄격 규칙이며 사유 코드는 Task 4 표를 따른다. 조회에서는 `Unknown`이 아니라 `Failed(<사유>)`이고 미확정 유지다. 조회 전용으로 amount 관련 `INVALID_AMOUNT`, `INVALID_FIELD_TYPE`, NOT_FOUND 계열에 근거 필드가 있을 때 `CONFLICTING_RESULT_FIELDS`가 있다.
- **작업 lease와 중복 조회 범위**: 작업자는 한 건씩 선점 → 조회(트랜잭션 밖) → 반영하고, `runOnce`는 `Propagation.NEVER`로 상위 트랜잭션 합류를 거부한다. lease가 유효하면 정상 경합에서 외부 조회는 작업당 한 번이다. 중복 조회는 (1) 작업자가 멈춰 lease가 자연 만료된 경우, (2) TX2 Unknown이 선점을 해제해 `now + 5s`부터 다시 선점되는 경우에만 허용한다. 조회는 새 승인을 만들지 않고 Mock 판정이 requestId 행 하나로 고정되며, 늦은 작업자의 결과는 반영 단계의 version·lease_owner 검사에서 버려진다. 기동 시 결제사 connect + read timeout 최댓값이 작업 lease 이상이면 WARN을 남긴다(기동 실패 아님). 한 실행 안에서 한 작업은 최대 한 번만 선점한다(이번 실행에서 선점한 작업 ID를 후보 선택 단계에서 제외). 반영이 실패한 작업은 재예약되지 않아 lease가 끝나면 다시 첫 후보가 되는데, 잠금 대기(InnoDB 기본 50초)가 lease(30초)보다 길면 같은 실행의 처리 한도를 그 작업이 모두 써서 다른 결제의 복구를 막았기 때문이다(Codex 최종 리뷰 M-1, 수정 전 한 실행에서 10회 선점 재현). 한계: 실행 단위 제외이므로 `max-tasks-per-run=1`이면 실행 사이의 공정성은 없고, 계속 실패하는 가장 오래된 작업이 다음 실행에서 먼저 재시도된다. 실패 작업의 재예약·격리는 2b에서 다룬다.
- **lease 주기 재조회 한계**: 반영 트랜잭션이 매번 롤백되거나 반영 검사에서 계속 버려지는 PENDING 작업은 재예약되지 않아 5분 상한 백오프가 아니라 작업 lease가 끝날 때마다 다시 조회된다. 불변식 위반으로 폐기한 경우는 WARN을 남긴다. 이런 작업은 30분 알림으로 드러나고 운영 조치는 2b 운영 API에서 다룬다.
- **알림 한계**: 30분 초과 알림은 선점 트랜잭션에서 `alerted_at`을 기록한 뒤 커밋 후 운영 로그 WARN 한 번이다. 기록 직후 로그를 쓰기 전에 프로세스가 종료되면 그 로그는 남지 않는다(다시 남기지 않는다). 지표 기반 감시는 Phase 5에서 보완한다. (Phase 5b에서 해소: `payment.recovery.unresolved.long`과 알림 `UnresolvedOver30Minutes`.) 로그에는 paymentId, attemptId, retryCount, 경과 시간, `last_outcome`만 넣는다.
- **M-6 FK 이월**: `idempotency_request.payment_id`, `orders.active_payment_id`의 FK는 2a에서 추가하지 않고 2b 이후로 넘긴다. 2a의 V3는 복구 스키마에 집중하며, FK 추가는 주문 잠금·결제 삽입 순서와 동시성 인수 테스트(T01·T02)에 미치는 영향을 따로 확인해야 하기 때문이다.
- **관리용 API**: Mock의 `POST /admin/reset`과 `PUT/DELETE /admin/clock`은 기본 꺼짐(404)이며 테스트 환경에서만 켠다. `GET /admin/stats`는 준비 확인용으로 항상 열려 있다.
- **SQL 오류 로그와 민감값(최종 리뷰 반영)**: 원장 유일 제약(`source_ref`)이 위반되면 Hibernate가 `Duplicate entry 'A:<extTxId>'`를 남긴다. 작업자 경로에서는 반영 롤백 뒤 재예약이 없어 lease마다 반복된다. Hibernate 7은 이 로그를 클래스 이름(`SqlExceptionHelper`)이 아니라 카테고리 `org.hibernate.orm.jdbc.error`로 남기므로, `application.yml` 공통 섹션에서 이 카테고리를 끈다(멱등 키 중복 줄도 함께 사라진다). 대신 `SqlFailureSummary`가 원인 체인에서 제약 이름, SQLState, 벤더 오류 코드만 뽑는다(5c 전에는 예외 메시지를 읽지 않았다. 5c부터는 JDBC 제약 위반에 한해 메시지에서 제약 이름만 뽑아 같은 허용 목록에 거른다. "Phase 5c 배치 결정"). 다만 Hibernate의 MySQL 추출기는 제약 이름을 오류 메시지의 문자열 구간에서 잘라 내므로, 중복된 값 안에 `' for key '...` 같은 문자열이 있으면 그 값이 제약 이름으로 나온다(실제 MySQL에서 멱등 키 `x' for key 'SENTINEL-CN`으로 재현, Codex 최종 리뷰 M-2). 그래서 마이그레이션에 정의된 제약 이름과 정확히 일치하거나 그 제약의 테이블 접두사(`<table>.`)만 붙은 경우에만 정규 이름을 출력하고, 그 외는 `constraint=UNKNOWN`이다. 마이그레이션에 제약을 추가하면 허용 목록도 갱신해야 하며 대조 테스트가 이를 강제한다. 결제 서비스의 멱등 충돌 판정은 로그용 정규화와 무관하게 기존 방식을 유지한다. 이 요약은 결제 경로(`PaymentService.pay`)의 오류 로그와 작업자의 선점 실패·작업 처리 실패 로그에 붙는다. SQLWarning 카테고리 `org.hibernate.orm.jdbc.warn`는 이번 문제와 무관해 켜 둔다.
- **승인 기록 보존 전제(Codex 최종 리뷰 L-2)**: `WINDOWED`의 확정 미처리 판정은 결제사 승인 기록이 끊김 없이 보존된다는 전제 위에 있다. Mock DB가 유실되거나 승인 이전 시점으로 복원되면, 기한이 지난 조회가 실제 승인을 찾지 못하고 `NOT_PROCESSED`를 저장한다. 앱은 이를 FAILED로 확정하고 재결제를 허용하므로 이중 승인이 될 수 있다. 빈 DB 자동 생성은 최초 기동 편의 기능이지 기록 복구가 아니다. 유실이나 복원이 의심되면 작업자와 신규 결제를 멈추고 기록을 대조한 뒤 재개한다(README "결제사 승인 기록 보존 전제"). 잘못 확정된 건의 정정은 2b에서 다루지 않고 Phase 4 대사로 이월했다.
- **선점 실패와 반영 실패의 구분(Codex 최종 리뷰 L-1)**: 반영 실패는 선점이 커밋된 뒤라 그 작업만 lease 뒤에 다시 시도된다. 선점 실패는 선점 트랜잭션이 롤백돼 lease·`alerted_at`이 남지 않고 그 실행이 끝난다. 원인이 특정 행이면 다음 폴링에서도 같은 첫 행에서 실패해 뒤의 작업과 30분 알림이 함께 밀린다. DB 전체 장애에서도 이전 실행이 끝난 뒤 폴링 간격(fixedDelay)마다 한 번씩만 시도하고 즉시 반복하지 않는다. 운영자는 연속된 선점 실패 로그와 기한이 지난 PENDING 작업 적체(README "복구 작업 점검"의 SQL)를 함께 본다. 문제 행 식별·격리는 2b 운영 기능, 연속 실패·적체 감시는 Phase 5 후속 후보다. → **해소(Phase 5b):** 연속 선점 실패와 적체를 지표와 알림으로 본다("Phase 5b 지표 결정"). 문제 행의 식별은 하지 않는다. **Phase 5d:** 선점이 결제사별 루프로 나뉘어, 한 결제사의 특정 행에서 막혀도 다른 결제사의 복구는 계속된다("Phase 5d 부하·복구 결정").

### Phase 2b 취소 결정 (2026-12-19)

설계 문서: `docs/superpowers/specs/2026-12-19-phase2b-cancel-design.md`. 취소 응답 코드는 위 "HTTP 응답 코드" 표에 합쳤고, 결제사 응답 검증 사유 코드는 Phase 2a의 사유 표를 그대로 쓴다(새 코드 없음).

- **Leg 활성 시도의 의미 확장(5.2)**: `payment_leg.active_attempt_id`는 "그 Leg에서 마지막으로 시작한 외부 호출"이다. 취소 TX1이 새 취소 Attempt로 바꾸고, 거절·미처리로 닫혀도 되돌리지 않는다. TX2와 작업자의 "활성 시도" 검사를 취소에도 그대로 쓰기 위해서다. 승인 Attempt는 AUTHORIZE 원장의 `attempt_id`로 찾는다.
- **원장 `U(leg_id, action)`(5.2)**: V4가 `payment_entry`에 `(leg_id, action)` 유일 제약을 더해 Leg당 AUTHORIZE 1건과 CANCEL 1건을 넘기지 못하게 한다(I-03 2차 방어선). 부분 취소·포인트 원장(Phase 3)에서 맞지 않으면 그때 바꾼다. (Phase 6b에서 바꿨다. 유일 제약은 `(leg_id, action, cancel_key)`이고 CANCEL 원장은 취소 건마다 1건이다.)
- **CANCELED 주문의 재결제 금지(5.2)**: CANCELED 결제는 주문의 활성 결제로 남아 같은 주문의 새 결제는 409다. 확정 원장을 가진 결제가 한 주문에 여럿 생기면 Phase 4 대사가 복잡해지기 때문이다. 다시 결제하려면 새 주문을 만든다.
- **`ALREADY_CANCELED`는 Unknown, `CONFLICTED` 행으로 고정(5.1, 리뷰 H-1)**: 원거래가 다른 취소 ID로 이미 취소됐으면 Mock은 409 `ALREADY_CANCELED`를 주고 요청 ID 행을 `CONFLICTED`로 저장한다. 앱은 이 응답을 확정으로 보지 않고 Unknown으로 둔다. Mock은 원거래를 잠그고 충돌을 기한 판정보다 먼저 검사하며, 조회 요청에는 `originalExtTxId`가 실려 기한 뒤에도 `NOT_FOUND_FINAL`이 아니라 `CONFLICT`가 나온다. 그래야 다른 곳에서 이미 취소된 건이 "미처리 확정 → PAID 복귀"로 잘못 돌아가지 않는다. `CONFLICT`는 CANCELING을 유지하고 `last_outcome = CANCEL_CONFLICT`로 남기며 그 상태에 들어올 때 WARN을 한 번 남긴다. 앱과 결제사 기록이 어긋난 것이라 격리하지 않고 운영자가 대조한다(README "CONFLICT 건 운영자 대조"). (Phase 6b에서 충돌 조건이 "다른 취소가 있다"에서 "남은 금액보다 많이 취소하려 한다"로 바뀌었다. 아래 "Phase 6b 부분 취소 결정".)
- **거절 응답의 금액 계약 통일(5.1, 리뷰 M-4)**: 취소 응답·취소 조회의 `REJECTED`도 `CANCELED`처럼 양의 정수 `amount`를 싣고, 앱은 취소 Attempt 금액과 대조한다. 다르면 확정하지 않고 UNKNOWN을 유지한다. 비어 있지 않은 `rejectCode`도 필수다(없거나 공백이면 `INVALID_DECLINE_CODE`).
- **PARKED 작업에 늦게 도착한 TX2(5.3, 리뷰 H-2)**: 확정 결과(금액 일치한 성공·거절)는 도메인 전이와 원장을 기록하고 같은 트랜잭션에서 작업을 DONE으로 바꾼다. `apply_failure_count`는 0으로 돌리고 `parked_at`·`last_failure`는 이력으로 남긴다. Unknown·금액 불일치는 작업을 PARKED로 두고 `next_run_at`·`retry_count`를 바꾸지 않으며 자동 재예약하지 않는다. DONE 작업에 도달한 TX2는 아무것도 바꾸지 않는다.
- **작업 유형과 operation 일치 검사(5.5, 리뷰 M-2)**: `INQUIRE_AUTHORIZATION`은 AUTHORIZE, `INQUIRE_CANCELLATION`은 CANCEL Attempt에만 쓸 수 있다. 어긋나면 조회 전에 `TASK_OPERATION_MISMATCH`로 버리고 반영 실패로 센다(승인 조회가 취소 Attempt를 확정하는 일을 막는다). 알 수 없는 작업 유형도 반영 실패다.
- **동시 취소의 보장 범위(5.3, 리뷰 M-1)**: 진행 중(SENDING/UNKNOWN)인 취소 Attempt는 결제당 최대 1개다. 키가 다른 두 요청은 Payment 잠금으로 직렬화되고 응답은 경로에 따라 정해진다. 직접 시작한 요청은 자기 TX2 결과, 새 키가 이미 CANCELING·CANCELED를 만나면 잠금을 얻은 시점의 상태(202·200), 같은 키 재요청은 현재 상태다. 첫 요청이 거절·미처리로 PAID에 돌아간 뒤라면 두 번째는 새 취소로 진행한다. (Phase 6b부터 같은 키 재요청은 그 취소 건의 상태로 답한다.)
- **취소 API의 scope와 소유자 확인 부재(5.3)**: 멱등 행의 `client_scope`는 대상 결제의 channel, payload 해시는 paymentId다(본문이 없다). 지금은 `GET /v1/payments/{id}`에도 소유자 확인이 없어 취소도 같은 수준이며, paymentId만 알면 취소할 수 있다. 인증을 도입할 때 조회와 취소를 함께 막는다. (5a에서 해소: 조회·취소·생성이 호출자의 소유권을 검사하고, 범위는 호출자별이다.)
- **조회 예외를 반영 실패로 세는 이유(5.6)**: 어댑터는 timeout·연결 실패·4xx/5xx·검증 실패를 모두 `Failed`로 바꿔 돌려주므로, 조회가 예외를 던지면 결제사 상태가 아니라 앱 쪽 결함이다. 그래서 `INQUIRY_EXCEPTION`으로 센다.
- **반영 실패의 범위와 격리(5.6)**: 반영 트랜잭션 롤백(`APPLY_ROLLBACK`), 불변식 폐기(`TASK_ATTEMPT_MISMATCH`, `TASK_OPERATION_MISMATCH`, `REQUEST_MISMATCH`, `MEMBERSHIP_MISMATCH`, `ATTEMPT_RESOLVED`, `PAYMENT_OR_LEG_NOT_OPEN`, 알 수 없는 유형), 조회 예외가 반영 실패다. `VERSION_CHANGED`·`OWNER_CHANGED`·`TASK_NOT_PENDING` 같은 정상 경합과 결제사 미해결(NOT_FOUND, PENDING, Failed, CONFLICT, AMOUNT_MISMATCH)은 세지 않고 격리하지 않는다. `RecoveryFailureRecorder`가 별도 짧은 트랜잭션에서 횟수와 사유를 기록하고 5초 → 15초 백오프로 재예약하며 3회(`max-apply-failures`)에 PARKED로 격리한다. 격리는 작업 행만 바꿔 Payment·Leg·Attempt는 격리 시점 상태 그대로 남는다. 반영 트랜잭션이 커밋되면(확정이든 재예약이든) 횟수는 0이 된다.
- **Attempt `next_check_at`의 변경 규칙(5.6, 5.7)**: 반영 실패 재예약과 운영자 재시도에서는 Attempt의 `next_check_at`을 바꾸지 않는다. Attempt를 잠그면 락 순서(Payment → Leg → Attempt → 작업)를 지켜야 하고 반영이 실패하는 원인이 그 잠금일 수 있기 때문이다. 결제사 미확정 결과를 정상 반영해 재예약할 때는(금액 불일치와 취소 충돌 포함) `next_check_at`을 작업의 `next_run_at`과 같은 시각으로 갱신한다(`CancellationRecoveryApplier.reschedule`, `RecoveryApplier.reschedule`). 실제 선점 기준은 작업의 `next_run_at`이다.
- **운영 토큰 인증(5.7)**: `/v1/ops/**`는 `X-Ops-Token`(`payment.ops.token`, 환경 변수 `PAYMENT_OPS_TOKEN`)을 상수 시간 비교하고, 운영자 식별 `X-Operator-Id`(1~64자, 영숫자·`-`·`_`)도 받는다. 없거나 틀리면 401이고, 토큰 설정이 비어 있으면 운영 API 전체가 401이다(설정 누락 시 열리지 않는다). 토큰은 로그에 남기지 않는다. 재시도는 조회만 예약하며 승인·취소를 다시 보내거나 운영자가 결과를 정하지 않는다(PDF p.6). 변경한 경우에만 같은 트랜잭션에서 `ops_audit_log` 한 행을 쓴다.

**구현 중 확정한 규칙(설계 문서에 없던 것)**

- **취소 거절은 `rejectCode`가 필수**: 취소 응답·취소 조회의 `REJECTED`에 비어 있지 않은 `rejectCode`가 없으면 거절로 인정하지 않고 사유를 붙인 Unknown(조회는 `Failed`)이다.
- **취소 원장 `source_ref` 형식**: `CANCEL:<provider>:<cancelExtTxId>`다(설계 문서의 `<provider>:CANCEL:<id>`를 바꿨다). 결제사 이름은 `^[A-Za-z0-9_-]{1,16}$`를 따라야 하고 `CANCEL`은 예약어라 결제사 이름으로 쓸 수 없다. 승인 `source_ref`(`<provider>:<extTxId>`)와 접두어로 구분돼 충돌하지 않는다.
- **반영 실패 백오프는 증가 전의 횟수를 쓴다**: 첫 실패는 5초, 둘째는 15초이며 셋째에서 격리한다.
- **재시도 시각은 MICROS로 절삭한다**: `DATETIME(6)` 저장과 응답·감사 로그의 시각이 어긋나지 않게 한다.
- **취소 응답은 경로별로 정한다**: 직접 시작한 요청은 자기 TX2 결과, 새 키가 CANCELING·CANCELED를 만나면 잠금 시점의 상태, 같은 키 재요청은 현재 상태다(위 "동시 취소의 보장 범위"). (Phase 6b부터 같은 키 재요청은 취소 건의 상태로 답한다.)
- **운영 목록 조회 입력 규칙(최종 리뷰 2차 M-1, M-2, L-1)**: `from`/`to`는 원본 값으로 `from <= to`를 검증한 뒤 마이크로초로 올림해 `from <= created_at < to`로 비교한다(절삭 금지). 올림 후 `1000-01-01T00:00:00Z` ~ `9999-12-31T23:59:59.999999Z` 밖이면 조회 전에 400이다. `state`/`outcome`을 빈 값으로 보내면 400, 생략하면 필터 없음이다.
- **운영 헤더는 각각 정확히 한 번**: `X-Ops-Token`과 `X-Operator-Id`가 중복되면 인증 실패(401)다.
- **존재하지 않는 운영 경로(최종 리뷰 F-1)**: 인증이 라우팅보다 먼저라 `/v1/ops/**`의 없는 경로도 토큰이 없으면 401(`OPS_UNAUTHORIZED`), 유효한 토큰이면 404다. 매칭 컨트롤러가 없으면 컨트롤러 예외 처리기가 동작하지 않아 인터셉터가 401 ProblemDetail을 직접 쓴다(본문은 컨트롤러 경로와 같은 공용 생성 지점을 쓰고 토큰은 담지 않는다). 이전에는 이 경우 500이 나갔다.
- **`Idempotency-Key` 중복 헤더(최종 리뷰 F-5)**: 결제 생성·취소에서 `Idempotency-Key`가 두 번 이상 오면 값이 같아도 400 `INVALID_REQUEST`로 거절하고 아무것도 만들지 않는다(String 바인딩은 중복 값을 `a,b`로 합쳐 다른 키로 처리하기 때문). 누락·공백은 `IDEMPOTENCY_KEY_REQUIRED`, 100자 초과는 `INVALID_REQUEST`로 기존과 같다.
- **운영 응답 `paymentId`(최종 리뷰 F-6)**: 작업의 소속 결제를 찾지 못하면 `paymentId`는 `null`이다(이전에는 0). 외래 키로 평소에는 생기지 않는다.
- **`HOLD`와 장애 주입은 테스트 전용**: Mock의 `/admin/cancellation-faults`(`DELAY_AFTER_SAVE`, `REJECT`, `HOLD`, `DROP_BEFORE_SAVE`)는 `MOCKPG_ADMIN_FAULT_INJECTION_ENABLED=true`일 때만 열리고 기본은 꺼짐(404)이다.

**이월 (설계 9절)**

- **잘못 확정된 건의 정정**: 결제사 기록 유실로 FAILED가 된 실제 승인 같은 건을 바로잡는 기능. 확정 원장은 수정하지 않고 별도 조정으로 기록한다는 I-06과 함께 설계해야 하며, 이런 건을 발견하는 Phase 4 대사에서 다시 본다.
- **FK 없는 두 컬럼(M-6)**: `idempotency_request.payment_id`, `orders.active_payment_id`. FK 추가가 주문 잠금·결제 삽입 순서와 동시성 인수 테스트(T01·T02)에 미치는 영향 확인은 독립 과제이며 Phase 3 시작 전에 다시 본다. → Phase 3 Task 1에서 해소(아래 "Phase 3 포인트 결정").
- **선점 실패 행 식별·적체 감시**: Phase 5. (적체와 연속 선점 실패의 감시는 Phase 5b에서 해소. 행 식별은 이월.) (Phase 5d: 연속 선점 실패 지표를 결제사별로 나눴다.)


### Phase 2c 라우팅 결정 (2026-12-20)

설계 문서: `docs/superpowers/specs/2026-12-20-phase2c-routing-design.md`. 운영 방법은 README "라우팅과 결제사 장애 격리"에 있다.

**사용자 결정**

- 라우팅 정책은 PDF대로 DB 정책 테이블 + 메모리 캐시이고, 시도에 정책 버전을 저장한다.
- 연결 실패(연결 거부·연결 timeout)까지 같은 결제 안에서 다음 결제사로 우회한다. 응답 timeout은 우회하지 않는다.
- 원거래 결제사 회로가 열려 있으면 취소는 접수 전에 503이다.
- 구현 방식은 ①(결제 서비스가 시도마다 기록)이다.

**설계자 판단 (틀리면 바꿀 수 있는 것)**

- `cardGroup`은 선택 필드이고 기본은 `GENERAL`이다. GENERAL이 아닐 때만 멱등 해시에 넣어 2c 이전 해시와 호환된다.
- Resilience4j를 쓰고 결제사별 CB·Bulkhead를 둔다. 기본값은 슬라이딩 윈도 20, 최소 호출 10, 장애율 50%, OPEN 30초, HALF_OPEN 3건, Bulkhead 20이다(가상값).
- 조회는 CB로 막지 않고 집계하지 않는다. 취소는 회로 상태만 보고 Bulkhead·집계에서 뺀다.
- 정책 캐시는 이전 갱신이 끝난 뒤 30초(fixedDelay, `payment.routing.refresh-interval`)마다 다시 읽고, 새 버전은 다음 적재 성공 시 반영된다. 갱신이 실패하거나 DB가 느리면 기존 캐시를 그만큼 더 오래 유지한다.
- `payment.gateway.connect-failure-as-not-sent=false`이면 연결 실패를 Unknown으로 분류한다(우회만 끄지 않는다). 우회만 끄고 NotSent로 두면 후보가 하나일 때 시도가 NOT_SENT로 닫혀 결제가 즉시 FAILED가 되고, 실제로는 도달했던 요청이라면 새 키 재결제가 이중 승인이 되기 때문이다. 회로·Bulkhead 거절 우회는 항상 켜져 있다.
- 503 검사는 멱등 재생·입력 검증·상태 판정 뒤, TX1 안에서 한다.
- 모든 후보 NotSent의 실패 근거는 새 `FailureEvidence` 값(`ALL_ROUTES_NOT_SENT`)이다. 결제 행에 사유 컬럼을 추가하지 않고 이유는 시도들의 `not_sent_reason`으로 남긴다.
- `payment.card_group`을 저장한다(경로 근거 재현에 필요). 2c 이전 행은 `GENERAL`이다.
- 설계 리뷰(2026-12-20) 반영: 회로 자동 전이를 켠다. 취소 결제사는 승인 원장 참조로 정한다. 허가 거절 전체가 NotSent인 결제는 201 FAILED다. 정책은 불변 스냅샷으로 교체하고 결제 단위로 고정한다.
- 시드 정책에 `PREMIUM → [B, A]` 예시 규칙을 둔다.

**운영 전제**

- 연결 실패 = 요청이 결제사에 도달하지 않음. 앱과 결제사가 **직접 연결**일 때만 참이다. L7 프록시·로드밸런서가 있으면 `payment.gateway.connect-failure-as-not-sent=false`로 둔다(2a의 승인 기록 보존 전제와 같은 방식으로 README에 적었다).
- JVM 속성 `jdk.httpclient.enableAllMethodRetry`는 꺼 둔다. 켜면 POST 자동 재전송 중의 연결 실패가 NotSent로 잘못 분류될 수 있다. 자동 재전송이 없다는 것은 어댑터 테스트로 고정했다.
- 회로 상태는 인스턴스 메모리에 있어 인스턴스마다 따로 판단한다. 공유는 이월이다.

**이월**

- 취소 연결 실패의 NOT_SENT 판정(지금은 Unknown → 조회로 정리), `Retry-After` 헤더, 정책 관리 운영 API.
- 결제사·채널별 승인율·지연 지표와 회로 상태 지표 → Phase 5. (Phase 5b에서 해소.)
- 분산 인스턴스의 회로 상태 공유, Redis 정책 캐시.
- M-6 FK(`idempotency_request.payment_id`, `orders.active_payment_id`) → Phase 3 Task 1에서 해소(아래 "Phase 3 포인트 결정").
- 정책 버전 불변을 DB로 강제(트리거) → 정책 관리 API와 함께. 이때 `restoreSeed`·`RoutePolicyCacheTest`의 시드 규칙 직접 편집도 고친다.
- 정책 규칙 값 형식 검증(`card_group`, `channel`) → 적재 시 `PolicyValidationException`.
- V5 시드 `created_at`은 `NOW(6)`이라 세션 시간대를 따른다(정보성 컬럼, 적용된 마이그레이션은 바꾸지 않음).
- 테스트 컨텍스트 캐시 상한(`spring.test.context.cache.maxSize`)을 두고 MySQL `--max-connections=600`을 기본값으로 되돌린다.
- `restoreSeed`가 시드 규칙(편집분)까지 복구하도록 보강.

### Phase 3 포인트 결정 (2026-12-23)

설계 문서: `docs/superpowers/specs/2026-12-22-phase3-point-design.md`

- **M-6 FK 추가(설계 §5.10)**: V6에서 `fk_idempotency_request_payment`(`idempotency_request.payment_id` → `payment.id`)와 `fk_orders_active_payment`(`orders.active_payment_id` → `payment.id`)를 추가했다. 부모 결제 행은 자식과 같은 TX1에서 생성되거나(결제) 같은 트랜잭션이 이미 잠그고 있어(취소) FK 검사의 공유 잠금이 새 경합을 만들지 않는다. 동시성 인수 테스트(T01·T02, `PaymentConcurrencyAcceptanceTest`)는 3회 반복에서 교착 없이 모두 통과했고 전체 테스트도 통과했다. 기존 데이터에 고아 행이 있으면 V6가 실패한다(정리 SQL은 넣지 않으며, 원인을 확인한 뒤 수동으로 바로잡는다). MySQL DDL은 트랜잭션이 아니므로 두 번째 `ALTER TABLE`만 실패하면 첫 번째 FK는 남는다. 이때는 남은 FK를 삭제하고 Flyway 이력을 복구한 뒤 다시 적용한다.

**Task 4 외부 리뷰 반영 (2026-12-23, `docs/superpowers/reviews/2026-12-23-phase3-task4-review.md`)**

채택한 정책

- **적립 한도 초과는 422 `POINT_BALANCE_LIMIT_EXCEEDED`(P2-1)**: 적립 뒤 잔액이 `long` 범위를 넘으면 거부한다. 한도는 표현 한계(`Long.MAX_VALUE − balance`)이며 업무상 보유 한도는 두지 않는다.
  - 기존 설계와의 대조: 설계 §5.8의 운영 적립 API는 400(형식·과거 만료)과 409(같은 `earnRef` 다른 내용)만 정했고 한도는 다루지 않았다. 이 프로젝트에서 422는 "형식은 올바르지만 현재 상태 때문에 처리할 수 없는 요청"에 쓴다(`AMOUNT_MISMATCH`, `CANCEL_REJECTED`, 설계 §5.8의 `INSUFFICIENT_POINTS`). 한도 초과는 계정의 현재 잔액에 따라 달라지는 거부라 같은 부류다. 400은 요청만 보고 판정할 수 있는 형식 오류에, 409는 같은 참조의 내용 충돌에 이미 쓰고 있어 섞지 않는다.
  - 판정 순서: 설계 §5.8의 순서(형식 → 재생 → 신규만 만료 검사 → 계정 잠금)는 그대로 두고, 한도 검사는 계정 잠금 뒤에 둔다. 한도 초과로 판정하기 직전에 `earnRef`를 한 번 더 조회한다. 같은 `earnRef`의 동시 요청이 계정 잠금을 기다리는 동안 먼저 커밋돼 한도를 채웠을 수 있고, 그때는 한도 초과가 아니라 재생(200)이나 내용 충돌(409)로 답해야 하기 때문이다(설계 §5.8 "기존 요청의 재생에는 유효기간 검사를 하지 않는다"와 같은 원칙: 재생 판정이 상태 검사보다 먼저다). 이 재조회는 호출자 트랜잭션이 READ_COMMITTED일 때만 뜻이 있다.
  - 거부되면 트랜잭션이 롤백되어 계정(신규 생성분 포함)·Lot·EARN·감사 로그가 남지 않는다. 업무상 보유 한도는 약관이 정할 값이라 두지 않았다(PDF p.20 "포인트 약관"은 실제 시스템에서 확정할 대상).
- **운영 포인트 API의 회원 ID는 양수만(P3-1)**: `POST /v1/ops/points/earn`의 `memberId`와 `GET /v1/ops/points/{memberId}`에 0 이하가 오면 400 `INVALID_REQUEST`이고 아무 행도 만들지 않는다.
  - 기존 설계와의 대조: 설계서와 스키마 어디에도 회원 ID의 범위 규칙은 없다. `orders.member_id`·`payment.member_id`는 `BIGINT NOT NULL`뿐이고 `OrderStub.of`도 검사하지 않는다. 결제 API는 회원 ID를 입력받지 않고 주문에서 가져온다. 회원은 이 프로젝트가 모델링하지 않는 외부 식별자다.
  - 채택 근거: 기존 계약에서 끌어낸 규칙이 아니라 **운영자 오입력을 줄이려고 새로 채택한 입력 정책**이다. 운영 적립은 사람이 값을 입력해 고객 자산(PDF p.11)을 만드는 유일한 경로이고, 0이나 음수는 누락·오타에서 나오기 쉬운 값이다. 외부 회원 ID가 실제로 0 이하일 수 없다는 보장은 이 프로젝트 안에 없으므로(스키마는 `BIGINT NOT NULL`뿐), 실제 회원 서비스가 그런 ID를 쓴다면 이 규칙을 풀어야 한다. 조회도 같은 규칙을 써서 두 API의 계약을 맞춘다.
  - 범위: 운영 API 입력에만 적용한다. 주문·결제·포인트 예약 쪽에는 규칙을 더하지 않는다(`point_account.member_id`에도 양수 CHECK가 없고 `PointReservationService.reserve`는 회원 ID의 부호를 보지 않는다). 주문은 외부 주문 서비스를 대신하는 Stub이라 회원 ID 검증은 그 서비스의 책임이고, 적용된 스키마에 CHECK를 더하려면 기존 데이터 확인이 필요하다.
  - 결과: 이 규칙 뒤로는 운영 API로 0 이하 회원의 계정을 새로 만들 수 없으므로, 그런 회원의 주문이 포인트로 결제하면 계정이 없어 422 `INSUFFICIENT_POINTS`다. 다만 규칙 도입 전에 만들어졌거나 SQL로 직접 넣은 0 이하 계정은 정리하지 않으며, 그 계정의 만료되지 않은 Lot에 예약되지 않은 잔액이 요청 금액 이상 있으면 **결제의 포인트 예약은 그대로 성공한다**. 그런 계정은 운영 조회 API로는 볼 수 없고 SQL로만 확인할 수 있다. 기존 0 이하 계정의 처리(이관·정리·조회 허용)는 정하지 않았다.

보류한 결정

- **적립 한도와 복원 여유분**: 적립 한도는 적립 시점의 잔액만 본다. 그래서 포인트를 쓴 뒤 다시 적립해 표현 한계까지 남은 여유분(`Long.MAX_VALUE − balance`)이 복원액보다 작아진 계정은, 이전 결제를 취소할 때 복원(RESTORE)의 `account.credit`이 `long` 범위를 넘는다. 복원은 만료 Lot의 즉시 만료(차감)보다 먼저 잔액을 올리므로(설계 §5.6의 3단계 → 4단계), 복원분이 곧바로 만료될 Lot이어도 같은 오버플로가 난다. 어느 경우든 예외로 트랜잭션이 롤백되어 잘못된 값이 기록되지는 않는다. 남는 상태는 결제 유형에 따라 다르다(취소 흐름은 설계 §5.5 기준이며 구현은 Task 8).
  - 복합결제: 취소 TX1이 이미 커밋된 뒤라 결제가 CANCELING에 남고, 취소 조회 작업의 반영이 계속 실패해 격리(PARKED)된다(설계 §5.5).
  - 포인트 단독 결제: 취소가 트랜잭션 하나라 전체가 롤백되어 결제는 PAID 그대로이고 취소 요청은 실패로 끝난다.
  - 충분조건: 적립 한도를 "회원의 모든 Lot `earned_amount` 합 ≤ `Long.MAX_VALUE`"로 잡으면 이 문제가 없어진다. 복원은 Lot별로 `earned_amount − remaining` 안에서만 일어나므로(Task 3) 어떤 복원 뒤에도 잔액이 그 합을 넘지 않는다. 다만 이는 평생 누적 적립 한도라는 새 업무 규칙이고 적립마다 합계 조회가 더해진다.
  - 보류 이유: 누적 한도를 둘지, 약관의 보유·적립 한도와 어떻게 묶을지는 업무 결정이다. 보유 한도만으로는 충분조건이 되지 않는다(쓰고 다시 적립하기를 반복하면 미복원 금액이 누적될 수 있다). 지금은 적립 시점의 표현 한계만 막는다. 현재 운영 API는 한 번에 표현 한계까지의 적립을 받으므로, 이 상태는 운영자가 그 규모(약 9.22×10^18P)의 값을 넣을 때 재현된다.

**사용자 결정 (2026-12-22)**

- 범위는 B다. 핵심 정합성과 보상 취소까지 구현하고 만료 배치는 이월한다.
- 구현 방식은 ①(설계 §4)이다. 포인트 예약은 TX1에서 하고, 확정·해제·복원은 카드 결과를 반영하는 트랜잭션과 같은 로컬 트랜잭션에서 한다. 별도 단계(②)나 외부 포트(③)는 택하지 않았다.
- 리뷰 기록: `docs/superpowers/reviews/`의 `2026-12-22-phase3-point-design-review.md`, `2026-12-23-phase3-point-plan-review.md`, `2026-12-23-phase3-task1-review.md` ~ `2026-12-23-phase3-task5-review.md`.

**원장 참조와 예약어 (설계 §5.1)**

| action | `ref_type` | `ref_id` | `payment_entry` |
|---|---|---|---|
| EARN | `EARN` | 운영 요청의 `earnRef` | 없음 |
| USE | `PAYMENT_LEG` | POINT Leg ID | AUTHORIZE, `POINT:USE:<legId>` |
| RESTORE | `PAYMENT_LEG` | POINT Leg ID | CANCEL, `POINT:RESTORE:<legId>` |
| EXPIRE(복원 직후 만료) | `RESTORE_LOT` | `point_reservation_lot.id` | 없음 |

- 원장은 `uk_point_ledger_ref_action (ref_type, ref_id, action)`으로 참조당 1건이다. POINT Leg의 `payment_entry.attempt_id`는 NULL이고, 기존 `(leg_id, action)` 유일 제약이 POINT Leg에도 그대로 맞는다.
- (위 표의 RESTORE·EXPIRE 행과 아래 첫 항목의 `(leg_id, action)`은 Phase 3 당시의 형식이다. Phase 6b부터 새 행은 아래처럼 남기고 옛 행은 바꾸지 않는다.)

| action | `ref_type` | `ref_id` | `payment_entry` |
|---|---|---|---|
| RESTORE | `PAYMENT_CANCEL` | 취소 건 ID | CANCEL, `POINT:RESTORE:<legId>:<cancelId>` |
| EXPIRE(복원 직후 만료) | `CANCEL_RESTORE` | `point_restore_lot.id` | 없음 |

- `payment_entry`의 유일 제약은 `(leg_id, action, cancel_key)`(`uk_payment_entry_leg_action_cancel`)다. `cancel_key`는 취소 건이 없으면(승인, 보상 취소, 옛 취소) 0이다.

`POINT`는 `CANCEL`처럼 결제사 이름 예약어다(대소문자 무시, `GatewayProperties.isReservedProviderName`). 설정 검증과 `RoutePolicyLoader`가 함께 쓴다.

**설계자 판단**

- **예약 TTL 미사용(설계 §5.4)**: `point_reservation.expires_at`은 예약 시각 + 30분으로 저장만 하며, 이 값으로 해제하는 작업은 없다. 예약은 결제가 PAID·FAILED가 될 때 함께 정리되고, 카드가 SENDING·UNKNOWN인 동안은 HELD로 남는다. 예외는 이상 예약이다. 카드 실패 반영에서 안전하게 해제하지 못했거나 보상 취소를 거쳐 FAILED가 된 결제는 예약이 HELD로 남을 수 있다.
- **복원과 즉시 만료(설계 §5.6)**: 원래 Lot으로 복원(RESTORE)하고, 복원한 Lot이 이미 만료됐으면(`expires_at <= now`) 같은 트랜잭션에서 그 배분액을 EXPIRE한다. `payment_entry`의 CANCEL 금액은 만료분을 빼지 않은 예약 금액 전체다.
- **보상의 정의(설계 §5.7)**: 카드 승인을 반영하는 트랜잭션에서 포인트를 확정할 수 없으면(`ConfirmBlock`: `NO_RESERVATION`, `NOT_HELD`, `MEMBER_MISMATCH`, `AMOUNT_MISMATCH`, `ALLOCATION_MISMATCH`, `LOT_MISMATCH`, `RESERVED_UNDERFLOW`) 영구 실패다. 카드 승인 기록은 남기고, POINT Leg는 FAILED(`POINT_CONFIRMATION_FAILED`), Payment는 RECOVERING(202), CARD Leg는 보상 취소 Attempt와 함께 CANCELING이 된다. 보상 취소가 확정되면 Payment는 FAILED(`COMPENSATED`)다. DB 오류·잠금 대기 초과 같은 일시 오류는 영구 실패가 아니며 반영 롤백 후 재시도한다.
- **"복구는 조회만" 원칙의 첫 예외**: 보상 취소는 복구 작업자(`SEND_COMPENSATION_CANCEL`)가 결제사에 명령을 보낸다. 근거는 (1) 보내기 전에 SENDING Attempt와 작업이 커밋돼 있고, (2) 같은 Attempt의 재전송은 같은 `cancelRequestId`라 결제사에서 멱등이며, (3) 이미 승인된 돈을 돌려주는 방향이라 이중 승인을 만들 수 없다는 것이다. 승인 재전송 금지는 그대로다. 보상 취소 전송은 회로 상태를 보지 않는다.

**설계 리뷰 반영 정책**

- **P1-1**: 보상 경로는 포인트 행(예약·계정·Lot·포인트 원장)을 바꾸지 않는다. 그 결과 남는 이상 예약의 후보는 "POINT Leg FAILED + 예약 HELD"로 식별하며, 금액은 계정·Lot·예약·배분을 대조해 확인한다(README "포인트 이상 예약 대조").
- **P1-2**: 운영자 재시도는 `SEND_COMPENSATION_CANCEL` 작업과 Attempt가 종료된 작업을 409 `OPS_RETRY_NOT_ALLOWED`로 거부한다(아래 "운영자 재시도 제한").
- **P2-1**: 보상 시도는 원승인(CARD Leg)당 `payment.compensation.max-attempts`회(기본 3, 허용 1~3, 범위 밖이면 기동 실패)다. 새 Attempt는 확정 미처리(조회 `NOT_FOUND_FINAL` → NOT_SENT)일 때만 만들고, 2번째는 직전 Attempt를 닫은 시각 + 5초, 3번째는 + 15초다. 미확정은 같은 Attempt를 계속 조회한다. 상한에 닿으면 작업을 PARKED(`COMPENSATION_EXHAUSTED`)로 둔다.
- **P2-2**: 적립은 형식 검증 → `earnRef` 재생 판정 → 신규 적립만 유효기간 검사 순서다. 재생·충돌 판정의 `expiresAt`은 마이크로초로 절삭해 비교한다. 적립 뒤 만료된 요청의 재전송도 200이다.
- **P2-3**: 운영 조회는 `available`(= `balance − reserved`)과 `spendable`(유효 Lot의 `remaining − reserved` 합)을 구분하고, 만료 경계는 예약·조회·복원 모두 `expires_at > now`가 유효다.
- **P3-1**: 사용 자격은 예약 시점에 확정한다. 확정할 때 Lot 만료를 다시 검사하지 않는다.

**구현 중 확정한 규칙 (설계서와 다르거나 설계서에 없던 것)**

- **마이그레이션 분리(§5.10 "V6 첫 부분")**: V6(FK), V7(포인트 스키마), V8(`point_reservation`의 `amount > 0` CHECK와 `status` 컬럼 `utf8mb4_0900_bin`, Task 2 외부 리뷰)로 나눴다. FK만 따로 되돌릴 수 있게 하고, 적용된 마이그레이션은 수정하지 않기 위해서다. V8은 기존 데이터가 제약을 어기면 실패하며 데이터를 고치지 않는다.
- **Lot 잠금 쿼리(§5.2 2단계)**: SQL에 만료·가용 필터를 넣지 않는다. 회원의 Lot 전체를 `idx_point_lot_member_id (member_id, id)`로 ID 순 잠금한 뒤 메모리에서 거르고 `(expires_at, id)` 순으로 배분한다(`PointLotRepository.findAllOfMemberForUpdate`, `LotAllocator`). 만료일 인덱스를 쓰는 실행 계획에서는 잠금 순서가 ID 순서와 달라질 수 있어, 쿼리는 `FORCE INDEX (idx_point_lot_member_id)`와 `ORDER BY id`를 고정한다. 이 인덱스는 설계 §5.1 표에 없는 추가 인덱스다. 교착이 없다는 근거는 같은 회원의 Lot 변경이 모두 `point_account` 행을 먼저 잠근다는 것이다. 확정·해제·복원은 `findAllOfMemberByIdInForUpdate`로 예약 회원이 소유한 배분 Lot만 잠근다.
- **확정 재생 제거(§5.9)**: `PointReservationService.confirm`은 HELD가 아니면 이미 CONFIRMED여도 `Blocked(NOT_HELD)`이며 아무것도 바꾸지 않는다. 도메인(`PointReservation`)의 "같은 목표 상태 재요청 무시"는 그대로다.
- **해제와 복원의 실패 방식(설계 공백)**: 손상된 예약의 `release`는 예외 대신 `Skipped(사유)`를 돌려주고 아무것도 바꾸지 않는다. 카드 실패 기록은 커밋되고 POINT Leg는 FAILED가 되며 WARN을 남긴다. 예약은 손대지 않으므로, HELD였던 경우에는 HELD 이상 예약으로 남는다(`NO_RESERVATION`은 예약이 없고 `NOT_HELD`는 HELD가 아니다). 이상 예약의 `amount`가 계정·Lot의 `reserved`에 묶인 금액과 같다는 보장은 없다. `restore`는 설계 §5.6대로 예외다. 복합결제 취소는 CANCELING에 남아 복구가 다시 시도하고(계속 실패하면 PARKED), 포인트 단독 취소는 전체가 롤백되어 PAID를 유지한다.
- **해제·복원의 기대값 대조(Task 3 외부 리뷰)**: `release`·`restore`는 결제의 회원과 POINT Leg 금액을 인자로 받아 예약과 대조한다. 복원은 USE 원장(회원, 참조, 차감액)까지 확인하며, `ref_type` 컬럼이 대소문자를 구분하지 않아 조회한 값을 Java에서 다시 비교한다. 배분 합계는 빼 나가며 비교한다(오버플로 방어). 해제 사유에 `MEMBER_MISMATCH`·`AMOUNT_MISMATCH`·`LOT_MISMATCH`가 있다.
- **결제 도메인(Task 5와 외부 리뷰)**: `Payment.markPaid`·`markCanceled`는 `LegLedger`로 Leg별 승인·취소 원장을 묶어 검사하고, 카드 Attempt 근거는 `CardLedgerEvidence`가 본다. POINT 원장은 `attempt_id` NULL과 참조(`POINT:USE:<legId>`, `POINT:RESTORE:<legId>`)를 검사한다. `markFailed`는 근거별 허용 상태를 `default` 없는 switch로 고정한다(`COMPENSATED`는 RECOVERING에서만, `POINT_CONFIRMATION_FAILED`는 Payment에 쓸 수 없다). `assignActiveAttempt`·`switchActiveAttemptForFailover`·`approve`는 CARD Leg 전용이다.
- **복합결제 TX1의 시각(Task 6 리뷰)**: 포인트 예약이 잠금을 기다릴 수 있어, 카드 Attempt와 복구 작업의 시각은 예약 뒤에 다시 읽는다. 대기 시간이 SENDING lease(10초)를 깎지 않게 한다.
- **보상 작업 전환(§5.7 "작업 유형을 바꾼다")**: `uk_recovery_task_attempt_type (attempt_id, task_type)`을 가진 작업 행의 유형은 바꾸지 않고, "SEND 작업 DONE + 같은 Attempt의 `INQUIRE_CANCELLATION` 작업 생성"을 한 트랜잭션으로 한다(첫 조회는 5초 뒤).
- **보상 전송 전 검증(계획 리뷰 P1-1)**: `CompensationSendGuard`가 짧은 트랜잭션에서 선점(작업 PENDING·version·owner·요청 식별), 작업 유형과 operation, Payment RECOVERING, CARD Leg CANCELING, 활성 Attempt, Attempt SENDING, 원승인(같은 Leg의 성공한 AUTHORIZE, 거래 ID, 결제사, `source_ref`, 금액)을 확인한 뒤 요청을 만든다. 비관적 잠금 대상은 Payment, CARD Leg, 보상 Attempt, 복구 작업(`RecoveryLocker`)이다. 원승인 참조(`findAuthorizationReferenceByLegId`), AUTHORIZE 원장, 승인 Attempt는 잠그지 않고 다시 읽어 검증하며, 요청의 원거래 ID는 이 참조에서 가져온다. 앱 코드에는 SUCCEEDED Attempt나 원장 행을 바꾸는 경로가 없어 잠그지 않는다(수기 SQL 변경까지 막지는 않는다). 원승인 조회(`findAuthorizationReferenceByLegId`)의 조건 강화는 고객 취소 경로에도 적용된다.
- **보상 시작 WARN**: 커밋 뒤 한 번 남긴다(paymentId, legId, reservationId, 사유. 금액 없음).

**운영자 재시도 제한 (Task 11, 2b 동작 변경)**

- 거부 대상은 `SEND_COMPENSATION_CANCEL` 작업(재시도하면 카드 취소를 다시 보낸다)과, 유형과 무관하게 대상 Attempt가 SENDING·UNKNOWN이 아닌 작업(`RecoveryGuard`가 `ATTEMPT_RESOLVED`로 버린다)이다. 2b의 일반 조회 작업에도 적용된다.
- 판정 순서: 작업 없음 404 `TASK_NOT_FOUND` → DONE 409 `TASK_DONE` → 유효한 lease가 있는 PENDING 409 `TASK_IN_PROGRESS` → 그 밖(PARKED, lease가 없거나 만료된 PENDING)에서 거부 대상이면 409 `OPS_RETRY_NOT_ALLOWED` → 기존 동작(200). 거부는 작업과 감사 로그를 바꾸지 않는다.
- `next_run_at`이 이미 현재 시각이라 기존에 변경 없이 200이던 호출도 거부 대상이면 409다.
- 운영 작업 목록의 `type` 필터는 `SEND_COMPENSATION_CANCEL`을 포함한 세 작업 유형을 받는다.
- Attempt 상태는 잠그지 않고 읽는다. 읽은 직후 종료되는 경합은 `RecoveryGuard`가 버리므로 무해하다.

**최종 리뷰 반영** (2026-12-23, Phase 3 병합 전 최종 리뷰)

- **만료 판정 시각(M-1)**: 예약과 복원은 계정·Lot 잠금을 모두 얻은 뒤에 `Clock`을 읽어 만료를 판정하고, 그 호출이 쓰는 포인트 행의 시각에도 같은 값을 쓴다. 호출자가 잠금 전에 읽은 시각을 쓰면 잠금을 기다리는 사이 만료된 Lot이 배분되거나 복원 직후 EXPIRE가 빠진다. `reserve`·`restore`는 시각 매개변수를 받지 않는다. 확정·해제는 만료를 판정하지 않으므로 그대로 받는다. 포인트 단독 결제는 예약 뒤에 시각을 다시 읽어 확정한다.
- **RESTORED 근거 확인(M-2)**: 이미 RESTORED인 예약은 회원·금액이 결제 기대값과 같고 그 Leg의 RESTORE 원장(`PAYMENT_LEG`, legId, 회원, +금액)이 있을 때만 `ALREADY_RESTORED`로 본다. 근거가 없으면 `IllegalStateException`으로 반영 전체를 롤백한다. 복합결제는 CANCELING에 남고(복구가 다시 시도하고 계속 실패하면 PARKED) 포인트 단독 결제는 PAID를 유지한다.
- **해제 실패 WARN(L-1)**: 보상 시작 WARN처럼 커밋 뒤에만 남긴다.

**알려진 잔존 상태** (운영 절차는 README)

- **이상 예약**: "POINT Leg FAILED + 예약 HELD". 자동 정정은 없고 Phase 4 대사 대상이다.
- **보상 REJECTED**: Payment RECOVERING, 보상 Attempt REJECTED, CARD Leg APPROVED, 작업 PARKED(`COMPENSATION_REJECTED`). 운영 재시도는 409이고 같은 주문의 새 결제도 409 `ORDER_ALREADY_HAS_ACTIVE_PAYMENT`다.
- **보상 시도 소진**: Payment RECOVERING, CARD Leg CANCELING, 마지막 Attempt NOT_SENT, 작업 PARKED(`COMPENSATION_EXHAUSTED`).
- **반영 실패로 PARKED된 전송 작업**: 작업자의 연속 반영 실패(`payment.recovery.max-apply-failures`, 기본 3)로 격리되면 Attempt는 SENDING, Payment는 RECOVERING이고 조회 작업이 없다. 결제사에는 이미 취소됐을 수 있다. 운영 재시도는 409라 자동 경로가 없고, 결제사 대조 후 수기 조치가 필요하다.

**이월** (설계 §9에 더해)

- 보상 REJECTED·시도 소진·전송 작업 PARKED 건의 운영 조치 API(새 보상 Attempt 생성 또는 조회 전환).
- 이상 예약의 정정(예약 해제·합계 보정). 확정 원장 불변(I-06)과 함께 Phase 4 대사에서 설계한다.
- 적립 한도와 복원 여유분(누적 적립 한도), 기존 0 이하 회원 계정 처리: 위 "Task 4 외부 리뷰 반영"에 있다.
- `point_ledger.action`·`ref_type` 컬럼의 정렬 규칙(지금은 테이블 기본값이라 대소문자를 구분하지 않음) → 다음 마이그레이션 후보.
- V8이 위반 데이터에서 실패하는지 검증하는 마이그레이션 테스트.
- 테스트 격리: 메서드 필터로 `ProviderReferenceGuardTest` 일부만 실행하면 SENDING 행이 남아 뒤 컨텍스트 기동이 실패할 수 있다(전체 실행은 통과).
- 만료 배치와 만료 임박 예약 우선 조회, 예약 TTL 해제, 부분 취소와 환불 배분 순서, 포인트 지표(Phase 5). 설계 §9 그대로다. (포인트 지표는 Phase 5b에서, 부분 취소와 환불 배분 순서는 Phase 6b에서 해소.)

### Phase 4a 정산 대사 결정 (2026-12-24)

설계: `docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md`.

#### 범위와 접근

- Phase 4를 셋으로 나눈다(사용자 결정). 4a는 매입 청구·원천 적재·승인·매입 대사, 4b는 지급 예정·은행 입금·수수료·입금 대사, 4c는 영업일 마감·스냅샷·조정·이슈 수동 종결·스케줄 실행이다. 수수료 정책 버전의 교체와 고정은 4c다. 처음에는 4a(대사)와 4b(마감) 둘이었다. 4a 설계서가 Codex 리뷰 4회에서 모두 FAIL이었고 지적이 지급 검증·적재 가시성·재평가 범위에 몰려, 2026-12-24에 지급·입금 대사를 4b로 떼어 냈다. 떼어 낸 초안은 커밋 `e15579c`의 설계서에 남아 있다.
- 사용자가 고른 세 가지(2026-12-23).
  - 외부 원천: 청구 접수·거래 내역·매입 결과와 지급 예정(4b)은 Mock이 만들고 은행 입금 파일(4b)만 테스트가 작성한다. Mock이 입금까지 만드는 것은 실제 기관 경계와 다르고, 테스트가 전부 만들면 청구를 받을 상대가 없고 승인 대사가 손으로 쓴 파일과의 비교가 된다.
  - 정정 범위: 불일치를 드러내기까지만 한다. 결제·포인트 상태는 바꾸지 않는다(잘못 실패 처리된 승인의 환불, 이상 예약 해제는 이월).
  - 작업 실행: Spring Batch를 쓰지 않는다. 청구만 상태 행(`acquisition_request`)을 갖고, 적재·대사는 유일 키로 멱등하게 다시 돌며, 실행 기록 한 종류로 동시 실행을 막는다.

#### 영업일

- 영업일은 `settlement.business-zone`(기본 `Asia/Seoul`)의 날짜이고 D의 구간은 `[D 00:00, D+1 00:00)`이다. 내부 원장의 영업일은 `payment_entry.created_at`이 속한 날이다.
- 내부 확정 시각은 결제사 승인 시각보다 이를 수 없고, 응답 유실 뒤 복구로 확정하면 하루 넘게 늦을 수 있다. 그래서 승인 대사는 날짜가 아니라 키(결제사·종류·요청 ID)로 맞추고, 날짜는 대응을 맞추는 데 쓰지 않는다. 어느 영업일 실행에서 평가할지, 승인 누락(`INTERNAL_MISSING`)의 대기 기한, 거래 내역에 없는 원장(`EXTERNAL_MISSING`)에서 어느 날짜의 파일까지 도착해야 하는지(시도 생성일~원장 영업일)에 쓴다.

#### Mock과 원천 파일

- 파일 내용을 바꾸는 장애(행 누락, 금액·ID 변조, 중복 행)는 Mock에 두지 않는다. Mock은 정직한 파일만 만들고, 테스트가 내려받아 고친 파일을 업로드 API로 올린다. 업로드와 내려받기는 같은 검증·적재를 탄다.

#### 스키마(PDF p.13에 더한 것)

- `import_file`: 원본 파일과 내용 해시·수집 시각 보존(PDF p.15). `reconciled_at`은 대사 반영 여부다.
- `provider_transaction_record`: 승인 대사의 외부 쪽. PDF는 대사 키만 정하고 테이블은 두지 않았다.
- `settlement_job_run`: 동시 실행 차단과 실행 이력.
- 추가 컬럼.
  - `acquisition_request.kind`: 매입·환불을 청구에 고정해 결과의 종류와 비교한다.
  - `acquisition_request.reject_code`: 거절 사유를 이슈의 `detail`과 조사에 쓴다.
  - `acquisition_request.submit_count`: 한 번이라도 보냈는지로 상쇄 가능 여부와 전송 여부를 가른다.
  - `acquisition_record.kind`: 청구의 종류와 비교한다.
  - `acquisition_record.preceded_submission`: 전송보다 먼저 온 결과를 정상 매입으로 인정하지 않는다.

#### 적재 규칙

- 같은 식별자인데 내용이 다른 행은 덮지 않고 `SOURCE_CONFLICT` 이슈를 만든다(PDF p.15). 덮으면 차이가 사라진다.
- 같은 (파일 종류, 결제사)의 적재는 영업일이 달라도 한 번에 하나만 돌고, 중단된(`LOADING`) 파일을 저장해 둔 원본으로 먼저 끝낸다.
- 대사는 `LOADED` 파일의 레코드만 읽는다. 위 두 장치 덕분에 `LOADED` 파일의 레코드가 중단된 앞선 파일에 가려지지 않는다.

#### 매입 청구

- 청구 단위는 카드 원장 한 줄이다(`ACQ-{payment_entry_id}`). 승인 원장은 `PURCHASE`, 취소 원장은 `REFUND`이고 포인트 원장은 청구하지 않는다.
- 매입 전에 취소된 건은 보내지 않고 `NETTED`로 둔다. 단 `submit_count = 0`일 때만이다. 한 번이라도 보냈으면 결제사가 접수했을 수 있다. (Phase 6b부터 "취소된"은 **전액** 취소를 뜻한다.)
- 응답을 잃은 청구는 조회 API 없이 같은 `requestId`로 다시 보내 확정한다. 전제는 Mock의 `requestId` 멱등이다.

#### 대사와 이슈

- 평가 단위는 승인 키 하나, 카드 원장 한 줄(또는 청구 없는 매입 결과 한 건), 포인트 예약 하나, 기대하는 파일 하나다. 평가하면 그 단계의 표 전체를 다시 적용한다.
- `RECONCILE(D)`의 평가 대상은 네 묶음이다. 내부에서 온 것(D의 원장, 청구 없는 원장, 청구 영업일이 D인 청구의 원장, 지난 성공한 대사 뒤 바뀐 청구의 원장), 아직 반영 안 한 원천 파일의 행, 열린 이슈의 단위(`SOURCE_CONFLICT` 제외), 설정된 결제사의 D 파일.
- 원천이 통째로 오지 않은 날도 0건으로 보이지 않게 `SOURCE_FILE_MISSING`을 만든다.
- 전송보다 먼저 온 매입 결과인지는 적재하는 순간에 `preceded_submission`으로 정하고 바꾸지 않는다. 시각을 비교하지 않는다. 그런 결과는 정상 매입으로 인정하지 않는다.
- 이슈 상태는 `WAITING`·`OPEN`·`RESOLVED`이고 유형마다 처리 구분(`AUTO`/`MANUAL`)이 하나다. 모든 대기에는 기한이 있다.
- 평가하지 않은 것은 해소가 아니다. 건너뛴 유형의 열린 이슈는 그대로 둔다.
- 4a에서 이슈를 해소하는 것은 대사뿐이다. 수동 종결은 4c다.

#### 실행 배타

- `RECONCILE`은 다른 어떤 정산 작업과도 동시에 돌지 않는다. `IMPORT_*`·`SUBMIT_ACQUISITION`은 같은 (작업 종류, 결제사)가 하나만 돈다.
- 실행의 모든 쓰기 트랜잭션은 자기 실행 행을 잠그고 아직 `RUNNING`인지 확인한 뒤에 쓴다. lease가 지나 `ABANDONED`가 된 실행은 더 쓰지 못한다.

#### 설계서에 없던 것을 구현하며 정한 것

- `settlement_job_lock` 테이블(행 1개)로 작업 시작을 직렬화한다. 설계 5.8이 구현자에게 맡긴 배타 방식을 이것으로 정했다.
- `import_file`의 `inserted_count`·`duplicate_count`·`conflict_count`: 이미 적재한 파일을 다시 넣었을 때 처음과 같은 결과를 돌려주려고 둔다(설계 5.5).
- 오류 코드 `SOURCE_FILE_REJECTED`(400, `reason` 속성)와 `ISSUE_NOT_FOUND`(404).
- Mock 접수 응답의 `acquisitionDate`: "재전송은 처음 정한 매입 영업일을 돌려준다"를 응답 필드로 구체화했다. 앱은 저장하지 않는다(매입 영업일의 근거는 매입 결과 파일).
- `reconciliation_issue.source_ref`·`resolution_ref`는 `VARCHAR(400)`이다.
- 정산이 보는 결제사 목록은 `payment.gateway.providers`의 키 집합을 `Binder`로 읽은 `settlementProviders` 빈이다. `settlement`가 `gateway.adapter`를 import하지 않게 하기 위해서다.
- 파일 거부 사유(`RejectReason`). 여러 사유가 겹치면 파일 앞에서 먼저 만난 것이다. 단 `INVALID_ENCODING`은 파일 전체를 먼저 디코딩하므로 뒤쪽의 잘못된 바이트라도 가장 먼저 잡힌다.

  | 사유 | 대상 |
  |---|---|
  | `INVALID_ENCODING` | 잘못된 UTF-8, BOM |
  | `HEADER_MISMATCH` / `COLUMN_MISMATCH` | 머리행 / 컬럼 이름 행이 기대와 다름. 매입 결과가 아닌 파일의 `PARTIAL` 머리행은 `HEADER_MISMATCH`다(4b) |
  | `MERCHANT_MISMATCH` | 지급 예정 행의 가맹점 ID가 `settlement.merchant-id`와 다름(4b) |
  | `UNSUPPORTED_CURRENCY` | 지급 예정 행의 통화가 `KRW`가 아님(4b) |
  | `MALFORMED_ROW` | 인용 밖 `\r`·CRLF, 닫히지 않은 인용, 컬럼 수, 필드 값 규칙, 꼬리행 뒤 내용, 꼬리행 형식 |
  | `ROW_OUT_OF_BUSINESS_DATE` | 행이 그 파일의 영업일에 속하지 않음 |
  | `TRAILER_MISSING` | 꼬리행 전에 파일이 끝남 |
  | `ROW_COUNT_MISMATCH` | 꼬리행의 행 수가 다름 |
  | `AMOUNT_SUM_MISMATCH` | 꼬리행의 합계가 다름(합계가 `long`을 넘는 경우 포함) |
  | `TOO_LARGE` | 크기 상한 초과. 파서가 아니라 크기를 재는 쪽이 던진다 |

#### 구현 중 내린 판단

- `acquisition_request.payment_entry_id`의 FK 검사는 `payment_entry` 행에 공유 잠금을 건다. 원장은 불변이고 정산은 커밋된 원장만 읽으므로 경합·교착 경로가 없다. "정산 트랜잭션은 결제 행을 잠그지 않는다"는 명시적 잠금 읽기·갱신을 하지 않는다는 뜻이다.
- 승인 원장 없는 취소 원장을 만나면 청구 생성은 예외로 실패한다(그 결제사의 생성 전체 롤백). 현재 도메인에서 생길 수 없는 불변식 위반이고, 조용히 건너뛰면 청구 누락이 "평가 대상 없음"으로 숨는다.
- `IMPORT_*` 작업은 D−1, D 두 파일을 모두 시도한다. 한 파일이 내려받기 실패·크기 초과·파싱 거부여도 다른 파일은 적재하고, 끝난 뒤 처음 만난 실패로 실행을 `FAILED`로 끝낸다. 거부된 D−1 파일이 D의 적재를 영구히 막지 않게 한다.
- 이미 `LOADED`인 파일을 다시 받아도 실행 요약에 그 파일의 저장된 세 건수와 `files` +1을 반영한다(운영 API 응답이 이전 결과를 돌려주게).
- 승인·매입 대사가 새로 만드는 이슈의 `business_date`는 그 대사의 영업일 D다. 원천 도착 이슈만 그 파일의 영업일이다.
- 거절(`REJECTED`)·상쇄(`NETTED`)된 청구에 매입 결과가 있으면 존재 여부 판정인 `NOT_ACQUIRED`와 `UNEXPECTED_ACQUISITION`만 평가한다. `ACQUISITION_REJECTED`·`DUPLICATE_ACQUISITION` 판정과 종류·금액·지연 비교는 하지 않는다(평가하지 않으므로 이미 열린 이슈는 그대로 남는다). 결제사 계약 밖의 상태라 운영자가 `UNEXPECTED_ACQUISITION`과 함께 조사한다.
- 거절된 청구의 `ACQUISITION_REJECTED` `detail`에는 청구의 거절 코드(결제사 응답 문자열, 1\~64자)를 그대로 넣는다. "`detail`에 금액·외부 거래 ID를 넣지 않는다"의 예외다. 같은 값이 `acquisition_request.reject_code`에 있다. 전송된 청구의 매입 결과가 거절이면 `RESULT_REJECTED`다.
- 실행 요약(`summary`)의 건수는 쓰기 트랜잭션 안에서 올리고 같은 트랜잭션에서 저장한다. 건수를 올린 트랜잭션이 롤백되면 본문은 예외를 그대로 던져 실행을 끝낸다. 그래서 `FAILED`·`ABANDONED` 실행의 요약은 마지막으로 커밋된 건수다. 대사(`RECONCILE`)의 요약은 수집한 대상 수이고 성공할 때만 저장된다.
- `ImportFileRepository.markReconciled`는 `MANDATORY` 전파다. 실행을 `SUCCEEDED`로 바꾸는 종료 트랜잭션 안에서만 불린다.
- 매입 접수의 409 `REQUEST_ID_CONFLICT`는 `UNKNOWN`이 아니라 `REJECTED`로 확정한다(설계의 "409 → `UNKNOWN`"을 바꿨다). `UNKNOWN`으로 두면 매번 다시 보내고, 그 요청 ID로 접수된 다른 원승인의 매입 결과가 금액·종류·영업일이 같을 때 정상 매입으로 인정된다. 그 밖의 409는 `UNKNOWN`이다.
- 매입 기한과 `ACQUISITION_LATE`의 기준일은 원장 영업일이다(설계의 청구 영업일 기준을 바꿨다). 청구 영업일은 청구 전송 작업을 거른 날만큼 함께 밀려, 이미 `OPEN`인 `NOT_ACQUIRED`가 `WAITING`으로 돌아가고 늦은 매입에 지연 이슈가 생기지 않았다.
- 승인 대사의 내부 금액은 확정 원장의 금액이고, 원장이 없을 때만 시도의 금액이다. 대사의 목적은 확정 원장과 외부 기록의 차이를 찾는 것이다.
- 정산 전송 클라이언트는 `connect-failure-as-not-sent` 값과 무관하게 `jdk.httpclient.enableAllMethodRetry`가 켜져 있으면 기동을 거부한다. 켜지면 "실행 한 번에 한 번만 전송"과 `submit_count`가 실제 전송 횟수와 어긋난다. 검사는 JVM 시스템 속성만 본다. `$JAVA_HOME/conf/net.properties`에만 켜 둔 경우는 잡지 못하므로 그 파일로도 켜지 않는다(README의 운영 전제).
- 원천 파일의 시각(`occurredAt`, `acquiredAt`)은 시 00\~23, 분·초 00\~59만 받고, `1582-10-15T00:00:00Z`보다 이르면 `MALFORMED_ROW`다. 그보다 이른 값은 DB에 며칠 어긋난 값으로 저장된다. `9999-12-31T24:00:00Z`는 10000년으로 해석돼 저장에 실패하고 파일이 `LOADING`에 남았다.
- 대소문자만 다른 결제사 이름(`A`, `a`)이 함께 설정되면 기동을 거부한다. 결제 테이블의 `provider`는 대소문자를 구분하지 않고 유일 키도 그래서, 그런 설정은 결제 단계에서 이미 뭉개진다. 정산이 결제 테이블을 읽을 때는 바이트 일치 조건을 더한다.
- 접수 응답의 `acquisitionDate`는 `YYYY-MM-DD`(네 자리 연도)만 받고 확장·음수 연도는 `UNKNOWN`이다.

#### 알려진 한계(4a에서 고치지 않음)

- 중단된 파일(`LOADING`)의 선완료가 재파싱에서 거부되면(파서 규칙·영업일 시간대가 바뀐 경우) 그 출처의 적재가 계속 실패한다. 해제 수단은 4d에서 본다. (4d에서 해소: `POST /source-files/{id}/revalidate`로 중단 파일을 다시 판정한다.)
- 청구가 없는 매입 결과 행을 적재하는 트랜잭션과 같은 결제사의 청구 생성이 동시에 돌면 교착이 날 수 있다(한쪽 실행이 `FAILED`, 다시 실행하면 복구). 코드 추론이며 재현하지는 않았다.
- 기존 Mock의 승인·취소 시각은 저장 전에 마이크로초로 자르지 않는다. 파일은 저장된 값으로 거르고 그 값을 내보내므로 행의 영업일과 파일의 영업일은 항상 같다.
- 설계 §7의 "평가가 전체 테이블을 훑지 않게 인덱스를 둔다"를 지키지 못했다. 대사의 대상 수집과 청구 생성이 `payment_entry` 전체를 훑는다(조건이 `OR`와 anti-join이라 인덱스 하나로 풀리지 않는다). Phase 5에서 측정·개선한다. (Phase 5c에서 측정: 원장 100만 행에서 대사 대상 수집 1.3초, 청구 생성 대상 조회 6.3초. 인덱스는 더하지 않았고 전체 스캔은 남아 있다.)
- 거부된 파일(`REJECTED`)은 원인을 고쳐도 같은 바이트면 다시 적재되지 않는다(저장된 거부 사유를 다시 검증하지 않고 돌려준다). 예를 들면 앱의 `business-zone`을 잘못 둬서 거부된 파일이다. 그 결제사·영업일·종류에 적재된 파일이 하나도 없으면 대사의 `SOURCE_FILE_MISSING`이 남아 숨지는 않는다. 해제 수단은 4d다. (4d에서 해소: 재검증 명령이 저장한 원본을 지금의 규칙으로 다시 판정한다.)
- 결제사가 응답하지 않아도 청구 작업은 건마다 timeout까지 기다리며 끝까지 보낸다. 그동안 `RECONCILE`은 409다. 연속 실패에서 멈추는 것은 4d의 비동기 실행과 함께 본다. (4d에서 해소: 연속 무응답이 `settlement.submit.halt-after-unresponsive`건이면 멈춘다. 비동기 실행을 더했다.)
- (4b에서 해소) Mock의 매입 접수가 자정에 걸쳐 커밋되면 닫힌 영업일 파일에 행이 늦게 생길 수 있던 한계. 4b는 지급 예정 파일을 내보낼 때 영업일을 닫고 닫기와 접수를 직렬화하므로, 닫힌 영업일의 매입 결과 파일은 바뀌지 않는다. 거래 내역 파일의 자정 전제(4a 설계 5.3)는 그대로 남는다.
- 기존 데이터가 있는 DB에 처음 도입할 때의 절차(도입 이전 원장을 청구·대사 대상에서 빼는 기준)는 정하지 않았다. 지금은 첫 실행이 과거 카드 원장 전부를 대상으로 삼는다.
- 실행 소유를 잃은 작업(`RunLostException`)은 운영 API에서 500이다. 응답 코드는 4d에서 정한다. (4d에서 해소: 409 `SETTLEMENT_RUN_LOST`.)
- (4b에서 해소) 매입 결과 파일에 원승인 ID가 없어 결과를 청구 내용과 묶을 수 없던 한계. 4b의 매입 결과 파일은 원승인 ID를 싣고, 원승인이 다른 결과는 `ACQUISITION_ORIGINAL_MISMATCH`로 드러나며 지급 계산에 넣지 않는다.

#### 이월

- 4b: Mock의 지급 그룹·지급 예정 파일, 은행 입금 파일, 수수료 정책과 계산, 입금 대사, T09의 입금 부분(100원 차이, 예정일 이전 대기).
- 4c: 영업일 마감·스냅샷·재실행 해시·조정 이력(T10, T11), 수수료 정책 버전의 교체와 고정, 이슈 수동 종결과 사유. 4c에서 구현했다.
- 4d: 스케줄·비동기 실행과 아래 "알려진 한계"의 해제 수단·응답 코드. 처음에는 4c로 넘겼으나 4c를 다시 나눴다(아래 "Phase 4c 영업일 마감 결정"). (4d에서 해소: 구현했다.)
- 잘못 실패 처리된 승인의 환불, 이상 예약 해제, 보상 취소의 운영 조치 API는 그 뒤의 별도 단계다(사용자 결정).

### Phase 4b 지급·입금 대사 결정 (2026-12-25)

설계: `docs/superpowers/specs/2026-12-25-phase4b-payout-deposit-design.md`.

#### 완결 판단 (사용자 결정, 2026-12-25)

- 지급 대상액 비교는 처음 나오는 합계 비교라 매입 결과가 덜 와도 불일치로 보인다. 그래서 "그 영업일의 매입이 다 왔다"의 근거가 필요하다.
- **닫기를 택했다.** Mock이 지급 예정 파일을 내보내면 그 영업일이 닫히고, 매입 결과 파일은 머리행에 최종본 여부를 쓴다. 지급 예정을 D+1에 알 수 있고, 완결의 근거가 두 시계의 일치가 아니라 결제사의 명시적 상태다.
- 배제: 4a의 시간 규칙을 늘려 X+1 영업일이 끝나면 확정하는 방식. 지급 예정을 예정일 당일에야 알고, 앱과 Mock의 시계가 같다는 전제에 기대며, 자정에 걸친 접수가 이미 내보낸 지급액을 바꾼다.

#### 4a 설계에서 이어받은 결정

- 지급 예정 파일을 내보내면 그 영업일 이하가 닫히고, 닫힌 뒤 접수된 청구는 다음 영업일 매입이 된다. 닫기와 접수는 직렬화한다.
- 매입 결과 파일에 최종본 표시(`FINAL`/`PARTIAL`)와 지급 그룹 ID를 더한다. 지급 대상액·수수료 비교는 최종본이 적재된 뒤에만 한다(`PAYOUT_UNVERIFIED`).
- 입금 차이는 지급 대상액·수수료·입금액 세 층으로 따로 비교한다. 지급 예정이 통째로 오지 않은 그룹도 평가 대상이다(`PAYOUT_MISSING`). 부분 입금도 예정일까지는 대기다.
- 지급 예정 행의 가맹점 ID를 검증한다.
- 지급 예정은 Mock이 만들고 은행 입금 파일만 테스트가 작성한다. 불일치를 드러내기까지만 한다. Spring Batch를 쓰지 않는다.

#### 초안과 다르게 정한 것

| 항목 | 초안 | 4b | 이유 |
|---|---|---|---|
| 우리 순매입액의 금액 | 매입 결과의 금액 | 청구의 금액 | PDF p.14의 식이 내부 금액 기준이고 4a의 순매입액 정의와 같다. 매입 결과 금액이 변조되면 차이가 매입 단계 이슈 하나로만 남는다 |
| 보류·음수 지급의 입금 판정 | 입금 층을 평가하지 않음 | 예상 입금액을 0으로 두고 항상 평가 | 평가를 건너뛰면 이미 열린 대기 이슈가 기한 없이 남는다 |
| 파일 도착에 따른 재평가 | 그 결제사·영업일의 그룹 전부를 다시 평가 | 열린 대기 이슈가 재평가를 맡음 | 4a의 방식이다. 파일 도착이 조건인 단위에는 이미 `WAITING` 이슈가 열려 있다 |
| Mock의 매입 영업일 | 닫힘 기준 하나 | 4a의 "처음 접수한 날 − 1일" 하한을 두고 닫힘 기준을 더함 | 하한이 늦게 접수된 매입을 그날의 적재 범위(D−1, D) 안에 넣는다 |
| 적재 작업의 D−1 재수집 | (4a 구현 전) | 유지하고 지급 예정에도 씀 | `PARTIAL`로 받은 영업일의 최종본과 하루 거른 지급 예정이 다음 실행에서 들어온다 |
| 원승인 ID | 없음 | 매입 결과 파일과 `acquisition_record`에 더하고 청구와 비교 | 4a가 4b로 넘긴 한계다 |
| 지급 그룹 조회 API | 없음 | 추가 | 지급 대상액 차이는 이슈의 금액만으로는 어떤 거래 때문인지 알 수 없다 |
| `PAYOUT_GROSS_MISMATCH`의 처리 구분 | `AUTO` | `MANUAL` | 최종본이 적재된 뒤의 차이는 원천이 불변이라 기다려도 풀리지 않는 것이 보통이다 |

#### Mock의 닫기와 지급 그룹

- 매입 영업일은 "요청의 영업일", "처음 접수한 날 − 1일", "마지막으로 닫힌 영업일 + 1일" 중 가장 늦은 날이다(닫힌 적이 없으면 셋째 항은 없다). `DELAY` 장애는 그 위에 더한다. 그래서 닫힌 영업일에는 어떤 접수도 들어가지 않는다. 같은 `requestId`의 재전송은 처음 정한 날을 돌려준다.
- 닫을 때 그 영업일 이하 그룹의 순매입액·수수료·지급 순액·지급 예정일을 확정해 저장한다. 요율이나 지급 지연 일수를 바꿔 다시 띄워도 닫힌 그룹의 파일은 바뀌지 않는다.
- 상태를 바꾸는 GET을 둔 이유: "그 영업일의 매입이 다 왔다"의 근거를 결제사의 명시적 상태로 두려면 영업일을 닫는 계기가 있어야 하고, 지급 예정 파일을 내보내는 것을 그 계기로 삼았다. 앱은 Mock을 닫는 별도 호출을 하지 않는다. 닫힘은 지급 예정 내려받기의 결과이고, 업로드로 들어온 지급 예정 파일은 Mock을 닫지 않는다.
- 그 결과 ③을 ①보다 먼저 실행하면 되돌릴 수 없이 D의 청구가 D+1의 매입이 된다. 실제 결제사가 가맹점 사정과 무관하게 마감하는 것과 같다.
- 상태를 바꾸는 GET이라 HEAD는 405이고 응답은 `no-store`다.

#### 원천 파일

- 머리행의 최종본 표시는 "이 영업일에 행이 더 생기지 않는다"는 결제사의 신호다. 앱은 지급 검증을 시작해도 되는지에만 쓴다. 앞서 적재한 행과 대조하는 기준으로는 쓰지 않는다(파일은 덧붙여지고, `FINAL`에 없는 기존 행을 철회로 보지 않는다).
- 새 원천에 좁은 금액 상한을 두지 않는다. 결제 요청·Mock·4a 파서가 양의 `long` 전체를 받으므로, 상한을 두면 정상 매입으로 만든 지급 예정 파일이 거부된다. 대신 합산은 정확한 전체 합으로 하고 `long`을 넘는 경우의 판정을 정했다. 어느 경우에도 대기 유형의 평가는 건너뛰지 않는다.
  - 순매입액이나 지급 대상액의 합산이 넘치면 `PAYOUT_GROSS_MISMATCH` `OPEN`이다. 구하지 못한 금액은 비우고 `detail`에 `AMOUNT_OVERFLOW`를 적으며, 수수료는 평가하지 않는다(최종본 적재 뒤의 비교다).
  - 입금 합계가 넘치면 `DEPOSIT_OVER` `OPEN`이다. 실제 금액은 비우고 `detail`에 `AMOUNT_OVERFLOW`를 적는다.
  - 두 금액은 구했는데 차이만 넘치면 예상·실제는 저장하고 `difference`만 비운다. 적재의 `SOURCE_CONFLICT`도 같다.
- 지급 예정 행의 가맹점 ID(`settlement.merchant-id`와 바이트 일치)와 통화(`KRW`)를 검증한다. 가맹점이 입금 대사 키에 들어간다(PDF p.14).
- `payoutRef`는 형식을 검증하지 않고 은행이 준 값 그대로 적재한다. 가리키는 지급이 없으면 대사가 `UNMATCHED_DEPOSIT`으로 드러낸다.

#### 수수료

- 그룹마다 `floor(순매입액 × 요율)`로 한 번만 절사한다. 거래별로 절사해 더하지 않는다. 순매입액이 0 이하면 0이다.
- 활성 정책에 그 결제사의 요율이 없으면 `FEE_MISMATCH` `OPEN`(`NO_FEE_RULE`)이다. 조용히 건너뛰면 수수료 검증 누락이 숨는다.
- 4b의 정책은 시드 버전 `1` 하나다(`A`, `B` 모두 `0.015000`). 버전 교체와 마감 고정은 4c다.

#### 매입 대사의 변경

- 결과의 원승인 ID가 청구의 원승인(그 Leg의 승인 시도의 외부 거래 ID)과 다르면 `ACQUISITION_ORIGINAL_MISMATCH`다. 이때 금액과 지연은 비교하지 않는다. 원승인 ID가 비어 있는 결과(V10 이전 적재)는 비교하지 않는다.
- **인정 결과**: 전송된 청구의, 전송보다 먼저 오지 않은, 먼저 적재된 `ACQUIRED` 결과 한 건이 종류와 원승인까지 청구와 같을 때다. 다르면 둘째 결과로 넘어가지 않고 인정 결과가 없다. 금액은 달라도 인정한다(`ACQUISITION_AMOUNT_MISMATCH`가 드러낸다). 결과를 고르는 코드는 매입 대사와 공유한다.

#### 내려받기 직전의 실행 소유 확인

- `IMPORT_*`는 파일을 내려받기 직전에 짧은 트랜잭션으로 실행 소유를 확인하고 lease를 연장한 뒤, 트랜잭션 밖에서 요청한다(업로드는 외부 호출이 없어 해당 없다). 지급 예정 내려받기는 Mock의 영업일을 닫는 되돌릴 수 없는 요청이라, lease를 잃어 `ABANDONED`가 된 실행이 다음 파일(D)을 요청하면 D가 닫힌다.
- 한계: 확인을 통과한 뒤 요청이 나가기 전에 멈춘 실행의 요청과 이미 나간 요청이 일으키는 닫힘은 막거나 되돌릴 수 없다.

#### 입금 대사

- 지급 대상액(①), 수수료(②), 입금액(③)을 따로 비교해 차이가 어느 층에서 생겼는지 남긴다. ①이 다르면 ②는 평가하지 않는다. 지급 상태(`NEGATIVE_PAYOUT`, `PAYOUT_HELD`)와 ③은 ①·②와 독립이다.
- 우리 순매입액은 인정 결과가 그 그룹을 가리키는 청구의 금액 합(`PURCHASE` +, `REFUND` −)이다.
- 예상 입금액은 지급 상태가 `SCHEDULED`이고 순액이 양수면 순액, 아니면 0이다. 보류·음수를 이 값으로 다뤄 입금 판정을 건너뛰지 않는다.
- 지급 예정이 있으면 대기가 될 수 있는 유형은 항상 평가한다. 건너뛰는 것은 `PAYOUT_GROSS_MISMATCH`와 `FEE_MISMATCH`뿐이다.
- 파일 도착에 따른 재평가(`PAYOUT_MISSING`, `PAYOUT_UNVERIFIED`의 해소)는 열린 대기 이슈가 맡는다.

#### 설계서에 없던 것을 구현하며 정한 것

구현 관리 중의 판정:

- P1: 닫기와 접수의 직렬화 테스트는 "막혀 있음"을 1초 `TimeoutException`으로 확인한다. 고정 sleep 금지는 조건을 기다리는 sleep을 겨냥한다.
- P2: Mock의 지급 그룹 ID를 동시에 만들 때의 재조회는 잠금 읽기(`FOR SHARE`)다. MySQL REPEATABLE READ에서 일반 `SELECT`는 방금 커밋된 행을 못 볼 수 있다.
- P3: 파일 형식을 바꾼 Task는 계획의 파일 목록에 빠진 픽스처도 고친다.
- P4: 입금 대사가 생기기 전의 중간 커밋에서는 새 두 종류의 파일이 평가 대상 없이 반영 표시만 된다. 지금 동작에는 영향이 없다.
- P5: 입금 파일 테스트 도우미(`support/DepositFile`)는 여러 테스트가 필요해진 시점에 만든다.
- P6: 지급 그룹 조회를 위한 읽기 전용 조회 메서드를 `settlement.infrastructure`에 더한다.
- P7: "같은 결과 선택 코드"는 인정 결과의 조건 1·2를 매입 대사와 공유한다는 뜻이다. 인정 결과는 거기에 종류·원승인 일치를 더한다.
- P8: 최종본이 적재되지 않은 그룹은 합산이 넘쳐도 `PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`를 올리지 않는다(`PAYOUT_UNVERIFIED`가 평가된다). 입금 합계의 넘침은 최종본과 무관하게 `DEPOSIT_OVER`다.
- P9: 요율이 없는 결제사의 그룹은 순매입액이 0 이하여도 순매입액과 지급 대상액이 같으면 `FEE_MISMATCH` `OPEN`(`NO_FEE_RULE`)이다.
- P10: 지급 그룹 상세의 이슈 목록은 그룹 참조(`PAYOUT:…`)의 이슈만 보여 준다. 그 그룹의 지급 예정 행에서 난 `SOURCE_CONFLICT`는 `GET /issues?stage=DEPOSIT`로 본다.
- P11: 그룹 목록의 `unresolvedIssues`는 `RESOLVED`가 아닌 이슈 수(`WAITING` 포함)다.

구현자 판단:

- Mock: `closed_at`은 Mock 시계다. 접수 시각은 닫힘 잠금을 얻은 뒤에 읽어 잠금 대기가 매입 영업일에 반영된다. 파일 내보내기의 오류 응답에도 `no-store`가 붙고, 미지원 `type`의 HEAD도 405다.
- 새 제약 11개를 `SqlFailureSummary` 허용 목록에 더했다.
- `PAYOUT_MISSING`·`PAYOUT_UNVERIFIED`에는 금액과 `detail`이 없고, 넘침이 아닌 `PAYOUT_GROSS_MISMATCH`에는 `detail`이 없다.
- 입금의 `payoutRef`는 약속된 형식으로 해석해 `payout_record`의 (`provider`, `payout_group_id`)와 바이트로 비교한다. 지급 예정의 도착 여부는 그 영업일의 `LOADED` 파일이 있는지로 본다(지급 예정 파일은 항상 `FINAL`이다).
- 지급 그룹 상세는 읽기 전용 트랜잭션 하나에서 읽어, 적재와 겹쳐도 한 스냅샷을 본다. 상세의 이슈는 만든 순서다.
- 그룹 목록은 페이지를 나누지 않는다. 지급 예정이 다른 영업일로 적재된 그룹도 그 지급 예정의 순액·예정일을 보여 준다. 조회의 그룹 ID는 빈 문자열과 64자(코드 포인트) 초과만 거부한다.

#### 기대나 준비를 고친 4a 테스트

승인·매입·내부 단계의 기대를 바꾼 것은 설계가 이름을 적은 두 가지(Q-10', P-7)뿐이다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `SettlementAcceptanceTest.q10b_requestAcceptedAfterFileWasFetchedIsLoadedNextDay` | D+1 매입, `ACQUISITION_LATE` `OPEN` | 닫힌 뒤의 접수다 |
| `AcquisitionReconcileTest.lostConflictResponseIsAcceptedUntilNextSubmitThenUnexpected` → `lostConflictResponseIsOriginalMismatchThenAlsoUnexpected` | 원승인 불일치를 기대 | 원승인 비교(P-7) |
| `SettlementAcceptanceTest.f1_…`, `t09e_…` | 준비에 `IMPORT_PAYOUTS` | 일별 순서에 ③이 생겼다 |
| `SettlementAcceptanceTest`의 `s1`, `t09c`, `t09d`, `t09e`, `q1`, `q10`, `q10b`, `f1`, `q7` 시나리오 | 입금 단계 기대 추가 | `stage = DEPOSIT` 이슈 |
| `ReconcileJobTest` | `importFiles`에 `IMPORT_PAYOUTS`, 파일 수·`SOURCE_FILE_MISSING` 건수(`missingFilesAreWaitingThenOpenThenResolved`, `emptyFilesCountAsArrivedAndOnlyMissingProviderIsReported`, `rerunKeepsRowsAndFirstSeen`, `filesAreMarkedReconciledOnlyOnSuccess`, `reconciledMarkAndSuccessAreAtomic`), 실행 요약의 `payoutGroups`·`deposits`, `requestsChangedSinceLastSuccessfulReconcileAreEvaluated`의 `NOT_DEPOSITED` 1건 | 지급 예정 파일과 입금 단계 |
| `OpsSettlementApiTest.invalidRequestsAre400WithoutRows` | 미지원 업로드 종류를 `UNKNOWN`으로 | `PAYOUTS`가 지원 종류가 됐다 |
| `OpsSettlementApiTest.settlementApiRequiresOpsToken` | 새 조회 경로 두 개의 인증 확인 | 경로 추가 |
| `IssueTypeTest.everyTypeHasExactlyOneHandling` | 새 유형 | 유형 추가 |
| `IssueRecorderTest`, `SourceFileImporterTest`, `AuthorizationReconcileTest`, `AcquisitionReconcileTest`, `AuthorizationRulesTest`, `AcquisitionRulesTest` | 금액의 타입(수치 기대는 그대로) | 이슈 금액이 부호 있는 `Long`이 됐다 |
| `SourceFileParserTest`, `SourceFileImporterTest`, `AcquisitionReconcileTest`, `ReconcileTargetsTest`, `SettlementJobRunnerTest`, `SettlementSchemaTest.identifiersAreCaseSensitive`, `CsvTamperTest`, `SettlementSupportTest.mockClientSubmitsAcquisitionAndDownloadsFile`, `AcquisitionRulesTest` | 픽스처와 호출부. `conflictsOfDifferentSourceTypesAndColonIdsDoNotCollide`의 `detail` 기대에 `payoutGroupId` | 파일 형식·스키마 변경 |
| Mock의 `SettlementFileControllerTest`, `AcquisitionFaultTest` | 파일 형식. 미지원 종류를 `payouts`에서 `unknown`으로 | 파일 형식 변경, `payouts` 추가 |

#### 알려진 한계(4b에서 고치지 않음)

- V10 이전에 적재된 `acquisition_record`는 원승인 비교와 지급 그룹 계산에서 빠진다. 그런 영업일의 파일을 새 형식으로 다시 받으면 새 컬럼 때문에 "내용 다름"(`SOURCE_CONFLICT`)으로 잡힌다. `DepositReconcileTest.recordsLoadedBeforeV10ConflictAndLeaveGroupUnmatched`가 이 동작을 고정한다.
  - 올린 뒤 첫 일별 실행의 D−1이 4a로 적재한 영업일이면, 운영자가 따로 다시 받지 않아도 그 D−1 재수집에서 일어난다.
  - 이전에 적재한 매입 행마다 `SOURCE_CONFLICT` `OPEN`이 남는다(파일은 `LOADED`). `detail`은 `ACQUIRED` 행이면 `originalExtTxId, payoutGroupId`, `REJECTED` 행이면 새 형식에서도 그룹 ID가 비어 있어 `originalExtTxId`뿐이다. 이전 적재분은 N에서 빠지므로, 그 지급 그룹의 지급 대상액이 N과 다르면 `PAYOUT_GROSS_MISMATCH` `OPEN`이 남는다(테스트처럼 그룹의 행이 모두 이전 적재분이면 예상 0, 실제 지급 대상액 전부). 매입과 환불이 상쇄되어 지급 대상액이 0인 그룹은 N도 0이라 이 이슈가 생기지 않는다.
  - 전환 때문에 생긴 것이며 결제사와의 실제 차이가 아니다. 두 유형 모두 `MANUAL`이라 4c의 수동 종결 전에는 닫을 수단이 없었다. 4c부터는 `POST /v1/ops/settlement/issues/{id}/close`로 두 유형의 이슈를 사유와 함께 종결하고 ⑥ 마감을 실행한다. `SOURCE_CONFLICT`는 대사가 다시 평가하지 않아 닫힌 채고, `PAYOUT_GROSS_MISMATCH`는 금액이 달라지지 않는 한 닫힌 채다. 확정되는 항목에는 이전 적재분이 빠진 순매입액이 그대로 적힌다.
- 파서가 `settlement.merchant-id`에 의존한다. 지급 예정 파일이 `LOADING`으로 남은 채 이 설정을 바꾸면 선완료(재파싱)가 `MERCHANT_MISMATCH`로 실패해 그 결제사의 지급 예정 적재가 막힌다. `LOADING`이 아니라 파일이 `MERCHANT_MISMATCH`로 `REJECTED`가 된 경우도 막힌다. 같은 바이트는 저장된 사유로 다시 거부되고 닫힌 영업일의 지급 예정 파일은 늘 같은 바이트라, `IMPORT_PAYOUTS`를 다시 실행해도 풀리지 않고 그 영업일의 `PAYOUT_MISSING`이 남는다. (4d에서 해소: 설정을 고친 뒤 그 파일을 재검증하면 풀린다.)
- 지급 그룹 하나를 읽을 때 구성 거래마다 사실을 다시 읽어 조회 수가 거래 수에 비례한다. 읽는 동안에는 쓰기가 없어 실행 lease가 연장되지 않는다. 큰 그룹의 성능은 Phase 5에서 본다. (Phase 5c에서 해소: 사실을 500건씩 묶어 읽는다. 10만 건 ⑥ 중앙값 11.04초, 최장 lease 간격 6.56초.)
- Mock의 그룹 합산이 `long`을 넘으면 지급 예정 내려받기가 500으로 실패하고 영업일이 닫히지 않는다.
- Mock은 청구의 가맹점 ID를 검증하지 않는다. 다른 가맹점 ID로 직접 청구하면 그 결제사의 지급 예정 파일 전체를 앱이 거부한다(단일 가맹점 전제).

#### 이월

- **Phase 4c**(구현함): 영업일 마감·스냅샷·재실행 해시·조정 이력(T10, T11), 수수료 정책 버전의 교체와 고정, 이슈 수동 종결과 사유.
- **Phase 4d**: 스케줄·비동기 실행, 4a가 넘긴 해제 수단들. (4d에서 해소: 구현했다.)
- 지급 보류의 해제. 같은 그룹의 상태가 바뀐 행은 지금 규칙으로는 `SOURCE_CONFLICT`다.
- 음수 지급의 상계, 은행의 입금 반환(음수 입금), 예정일보다 늦은 입금의 분류.
- 주말·공휴일 영업일 달력(지급 예정일은 달력일이다), 다중 가맹점·통화·계좌, 부분 취소. (부분 취소는 Phase 6b에서 구현했다.)
- 최종본이 앞서 받은 행을 빠뜨린 것을 찾는 것. 빠진 행들이 서로 상쇄되어 금액이 맞으면 4b의 이슈로 드러나지 않는다.
- 거래 내역 파일의 자정 전제(4a 설계 5.3). 닫기는 매입 결과와 지급 예정에만 적용된다.
- 지급 예정일 경과 미입금, 차이 금액, 이슈 평균 처리시간 지표(PDF p.17)와 10만 건 배치 측정 → Phase 5. (지표는 Phase 5b에서 해소. 10만 건 측정은 5c로 이월.) (Phase 5c에서 10만 건을 측정했다. "Phase 5c 배치 결정".)
- 잘못 실패 처리된 승인의 환불, 이상 예약 해제, 보상 취소의 운영 조치 API → 그 뒤의 별도 단계(사용자 결정).

#### 설계 리뷰

- 설계서는 Codex 리뷰 3회에서 모두 FAIL이었고, 지적 1건은 기각했다. 3회차의 중간 심각도 2건은 고쳤으나 다시 검증하지 않았다.
- 구현은 Codex 리뷰를 2회 받았다. 1회차는 FAIL(중간 1건: 내려받기 전에 실행 소유를 확인하지 않아 lease를 잃은 실행이 결제사의 영업일을 닫을 수 있음, 낮음 3건)이었고 네 건을 모두 고쳤다. 2회차는 PASS(낮음 3건: 실행 요약의 그룹 수가 평가 대상으로 모은 수라는 점, 255자 `payoutRef`의 적재·대사 통합 테스트, 전환 한계 문구의 조건)였고 세 건을 고쳤다. 2회차 뒤의 수정은 Codex가 다시 보지 않았다.

### Phase 4c 영업일 마감 결정 (2026-12-25)

설계: `docs/superpowers/specs/2026-12-25-phase4c-settlement-close-design.md`.

#### Phase 4를 다시 나눈 것 (사용자 결정, 2026-12-25)

Phase 4의 남은 이월을 4c(영업일 마감, 스냅샷과 해시, 중단 후 재실행, 조정 이력, 수수료 정책의 적용 시작일, 이슈 수동 종결. T10·T11)와 4d(스케줄·비동기 실행, `LOADING`·`REJECTED` 원천 파일의 해제 수단, 실행 소유를 잃은 작업의 응답 코드)로 나눴다. 4d의 항목은 마감과 독립이고, T10은 지금의 동기 실행과 테스트 훅으로 검증할 수 있다.

#### 사용자 결정 (2026-12-25)

- **미해결 이슈가 있는 건은 건별로 제외한다.** 검증된 그룹만 확정하고, 남은 그룹은 이슈가 풀리거나 수동 종결된 뒤 같은 영업일의 다음 회차가 확정한다. 배제: 하나라도 미해결이면 거부(이슈 하나가 정상 그룹까지 막고 수동 종결이 마감 통과용이 된다), 운영 승인으로 포함(틀렸을 수 있는 금액이 확정된다).
- **조정은 운영자가 기록한다.** 조정은 다음 마감 회차의 항목이 되고, 열린 이슈는 그 조정을 근거로 수동 종결한다. 배제(이월): 조정을 대사의 예상 금액에 더하는 방식. 배제: 정책을 바꾸면 차액을 자동으로 만드는 방식(T11이 요구하는 범위를 넘는다).
- **정책 교체는 적용 시작 영업일이다.** 배제: 활성 버전을 즉시 전환하는 방식(교체 시점에 미마감인 과거 그룹에 거짓 `FEE_MISMATCH`가 뜬다).
- **마감 항목의 단위는 지급 그룹 항목과 구성 거래 행이다.** 배제(이월): 매입 전에 상쇄된 쌍과 거절된 청구를 항목으로 넣는 방식. 배제: 카드 원장 한 건이 항목인 방식(수수료를 그룹마다 절사한 값을 담을 곳이 없다).
- **마감 기준은 지급 예정까지의 검증이다.** 입금은 조건이 아니다. 입금 차이는 마감 뒤에 이슈로 드러나고 조정과 수동 종결로 닫는다.
- **수동 종결은 `OPEN`만 닫고 새 상태 `CLOSED`를 둔다.** 사유는 필수이고 조정을 근거로 달 수 있다.

#### 작성자가 정한 것

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 재실행 구조 | 준비 트랜잭션에서 회차와 대상을 고정 → 대상 단위 청크로 계산·커밋 → 종료 트랜잭션에서 해시와 확정 | PDF p.15의 배치 경계다. 한 트랜잭션에 통째로 하면 재시작이 자명해져 T10이 검증하는 것이 없다 |
| 미완료 회차의 보호 | `PREPARED` 회차가 있으면 청구·적재·대사 작업을 409로 막는다 | 중단과 재실행 사이에 입력이 바뀌면 "같은 입력, 같은 해시"가 성립하지 않는다 |
| 미완료 회차의 포기 | 운영 명령으로 `PREPARED` 회차를 포기할 수 있다 | 위 보호가 풀 수단 없는 차단이 되지 않게 한다 |
| 대상과 스냅샷의 분리 | 준비 단계의 결정은 대상 테이블에, 확정 내용은 삽입만 하는 항목·행 테이블에 둔다 | 항목·행에 갱신이 없어야 I-06을 코드 구조로 지킬 수 있다 |
| 해시의 범위 | 업무 내용만 정해진 순서로 넣는다. 자동 증가 ID와 시각은 넣지 않는다 | 처리 순서와 중단 여부가 해시에 영향을 주지 않는다 |
| 마감의 선행 조건 | 마지막으로 성공한 대사 뒤에 청구·적재 작업도 정책 등록도 없어야 한다 | "평가하지 않은 것은 해소가 아니다"를 마감에 적용한다 |
| 대사의 평가 대상 확대 | 수동 종결한 이슈의 단위와, 새로 등록한 정책이 적용되는 미마감 그룹을 다시 평가한다 | 마감은 저장된 이슈를 믿으므로 조건이 바뀐 단위를 대사가 빠짐없이 다시 봐야 한다 |
| 준비 단계의 재확인 | 지급 묶음의 판정을 그때의 값으로 다시 구해 저장된 이슈와 맞지 않으면 제외한다 | 대사의 평가 대상에 빈틈이 있어도 검증되지 않은 금액이 확정되지 않게 하는 안전망이다 |
| 같은 시작일의 정책 버전 | 허용하고 나중에 등록한 것이 이긴다 | 버전과 요율이 불변이라 잘못 넣은 요율을 바로잡을 길이 이것뿐이다 |
| 넘침·요율 없음 | 금액을 구할 수 없는 그룹은 수동 종결해도 제외한다 | 구하지 못한 값을 스냅샷에 확정할 수 없다 |
| 조정 명령의 재전송 | 호출자가 주는 `adjustmentRef`로 구분한다 | 포인트 적립의 `earnRef`와 같은 방식이다 |

#### 마감의 선행 조건

새 회차를 준비할 때만 본다. 하나라도 채우지 못하면 409 `SETTLEMENT_CLOSE_NOT_READY`이고 회차를 만들지 않는다.

| `unmet` | 조건 | 이유 |
|---|---|---|
| `NO_RECONCILE_OF_DATE` | 영업일 D의 `RECONCILE`이 한 번은 성공했다 | D의 기대하는 파일이 한 번은 평가돼야 한다 |
| `JOB_AFTER_RECONCILE` | 마지막으로 성공한 대사 뒤에 시작한 `SUBMIT_ACQUISITION`·`IMPORT_*` 실행이 없다(상태를 가리지 않는다) | 실패한 실행도 청구 상태나 레코드를 일부 커밋했을 수 있다. 선후는 실행 행의 ID로 가린다. ID는 작업 시작 잠금 아래에서 매겨져 시작 순서와 같고, 시각은 같은 값이 나올 수 있다 |
| `UNRECONCILED_FILE` | `LOADED`인데 대사에 반영되지 않은 파일이 없다 | 적재한 원천을 아직 평가하지 않았다 |
| `UNRECONCILED_POLICY` | 대사에 반영되지 않은 정책 버전이 없다 | 등록하면 미마감 그룹을 새 정책으로 다시 평가해야 한다 |

#### 포함·제외 판정

후보는 매입 영업일이 D이고 아직 어느 항목에도 없는 지급 그룹이다(지급 예정이 D인 그룹과, 지급 예정 없이 D의 `ACQUIRED` 결과만 가리키는 그룹). 위에서부터 처음 맞는 사유로 제외하고 하나도 맞지 않으면 포함한다.

| 순서 | 조건 | `exclusion_reason` |
|---|---|---|
| 1 | 지급 예정이 없다 | `NO_PAYOUT` |
| 2 | 최종본이 적재되지 않았다 | `NOT_FINAL` |
| 3 | 준비한 정책 버전에 그 결제사의 요율이 없다(버전이 없는 경우 포함) | `NO_FEE_RULE` |
| 4 | 종류별 청구 금액 합, 우리 순매입액, 지급 대상액 가운데 하나라도 `long`을 넘는다 | `AMOUNT_OVERFLOW` |
| 5 | 딸린 이슈에 `WAITING`·`OPEN`이 있다 | `OPEN_ISSUE` |
| 6 | 재확인에서 저장된 이슈와 맞지 않는 발견이 있다 | `VERDICT_CHANGED` |

- 재확인은 고정할 정책과 지금의 값으로 `DepositRules.judgeGroup`을 다시 구해, 지급 묶음의 발견마다 같은 유형의 이슈가 `CLOSED`이고 예상·실제 금액이 같은지 본다. 정상 흐름에서는 생기지 않는다. 생겼다면 대사를 다시 실행하고, 그래도 남으면 대사의 평가 대상에 빈틈이 있는 결함이다.
- 대기 중인(어느 항목에도 없는) 조정은 영업일을 가리지 않고 전부 대상에 넣는다.
- 포함한 그룹과 조정이 하나도 없으면 회차를 만들지 않고 작업은 성공으로 끝난다.

**딸린 이슈**는 포함·제외 판단과 `closed_issue_count`에 함께 쓴다.

| 묶음 | 이슈 |
|---|---|
| 지급 | 그 그룹 참조의 `DEPOSIT` 단계 이슈 가운데 `PAYOUT_MISSING`·`PAYOUT_UNVERIFIED`·`PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`·`NEGATIVE_PAYOUT`·`PAYOUT_HELD` |
| 매입 | 구성 거래(그 그룹을 가리키는 `ACQUIRED` 결과)마다. 대응 청구가 있으면 그 원장 단위 이슈, 없으면 그 결과 단위 이슈 |
| 승인 | 대응 청구가 있는 구성 거래 원장의 승인 키 단위 이슈 |
| 원천 상충 | 그 그룹의 지급 예정 행, 구성 거래의 매입 결과 행, 그 원장의 승인·취소 거래 내역 행을 가리키는 `SOURCE_CONFLICT` |

- 입금 층(`NOT_DEPOSITED`, `DEPOSIT_SHORT`, `DEPOSIT_OVER`)과 `UNMATCHED_DEPOSIT`을 뺀 이유는 마감 기준이 지급 예정까지의 검증이기 때문이다. `SOURCE_FILE_MISSING`의 영향은 `NOT_FINAL`·`NO_PAYOUT`과 원장 단위의 대기 이슈로 잡힌다.
- 지급 보류와 음수 지급은 딸린 이슈다. 운영자가 확인하고 수동 종결해야 그 그룹이 확정된다.

#### 중단, 재실행, 포기

- `PREPARED` 회차는 전체에서 하나뿐이다(DB 제약). 있는 동안 청구·적재(업로드 포함)·대사와 다른 영업일의 마감은 409 `SETTLEMENT_CLOSE_IN_PROGRESS`다. 조정 기록, 이슈 수동 종결, 정책 등록, 조회는 막지 않는다. 준비 단계가 대상과 정책을 이미 고정했다.
- 실행 충돌 검사가 미완료 회차 검사보다 앞선다. `PREPARED` 회차가 있어도 마감 실행이 아직 `RUNNING`이고 lease가 남았으면 다른 작업은 409 `SETTLEMENT_JOB_RUNNING`이고, 그 실행이 `FAILED`이거나 lease가 지난 뒤에는 409 `SETTLEMENT_CLOSE_IN_PROGRESS`다.
- 다음 `CLOSE_SETTLEMENT(D)`는 선행 조건과 준비를 건너뛰고 `processed`가 거짓인 대상부터 이어 간다. 항목의 삽입과 대상의 처리 표시는 한 트랜잭션이고, `settlement_item.source_ref` 유일 키가 중복을 한 번 더 막는다.
- 포기는 `PREPARED` 회차의 항목과 행을 지우고 회차를 `ABORTED`로 남긴다. 대상 행은 남기고 회차 번호는 다시 쓰지 않는다. 그룹과 조정은 다음 회차의 후보로 돌아간다. `CLOSED` 회차는 포기할 수 없다.
- 포기 명령은 lease가 지난 `RUNNING` 실행을 직접 `ABANDONED`로 바꾼다. `PREPARED` 회차가 있는 동안 다른 작업의 시작 트랜잭션은 거부되며 롤백되어 중단 처리가 남지 않기 때문이다. lease가 남은 마감 실행이 있으면 409 `SETTLEMENT_JOB_RUNNING`이다.

#### 스냅샷의 내용

- 그룹 항목은 예정일·지급 상태, 종류별 합(`purchase_sum`, `refund_sum`)과 우리 순매입액, 고정한 정책 버전과 요율, 우리 수수료, 지급 예정의 순액·수수료·합, 예상 입금액, 수동 종결한 딸린 이슈 수를 담는다.
- N ≠ G이거나 F ≠ 결제사 수수료인 그룹도 그 이슈가 수동 종결됐으면 확정한다. 두 값을 있는 그대로 적고 맞춘 값을 만들지 않는다.
- 입금 합계는 적지 않는다. 마감 조건이 아니고 마감 뒤에 바뀐다.
- 순매입액에 들어가지 않은 구성 거래도 행으로 넣고 빠진 사유를 적는다. N과 G가 다른 그룹을 확정했을 때 무엇이 빠졌는지 남아야 한다.

#### 수수료 정책의 적용 시작일과 고정

- 영업일 X에 적용할 버전은 `effective_from ≤ X`인 버전 가운데 시작일이 가장 늦은 것이고, 같으면 나중에 등록한 것이다.
- 그룹 하나의 정책은 `CLOSED` 회차의 항목에 있으면 항목에 적힌 버전과 요율이고, 아니면 그룹의 매입 영업일에 적용할 버전이다. 대사와 지급 그룹 조회가 같다.
- 버전과 요율은 등록 뒤 바꾸거나 지우지 않는다. `effective_from`은 과거여도 된다. 소급 등록은 마감된 그룹을 바꾸지 않고 미마감 그룹에 적용된다.
- 대사는 반영되지 않은 버전이 있으면 그 가장 이른 시작일 이후가 매입 영업일인 미마감 지급 그룹을 전부 다시 평가하고, 수집 때 본 버전들의 `reconciled_at`을 성공 표시와 같은 트랜잭션에서 채운다. 수집 뒤에 커밋된 등록은 다음 대사가 다시 본다.
- 준비 단계가 D에 적용할 버전을 회차에 적고 그 회차의 그룹 항목은 모두 그 버전과 요율을 쓴다.

#### 수동 종결(`CLOSED`)

| 이슈 상태 | 대사의 판정 | 결과 |
|---|---|---|
| `CLOSED` | 해소 | `CLOSED` 그대로. 사람이 닫은 기록을 `RESOLVED`로 덮지 않는다 |
| `CLOSED` | 발견, 예상·실제 금액이 이슈의 값과 같다(둘 다 비어 있는 것 포함) | `CLOSED` 그대로. `last_seen_at`만 바꾼다 |
| `CLOSED` | 발견, 금액이 다르다 | 다시 연다. 종결 기록은 남는다 |

- 비교하는 것은 예상·실제 금액뿐이다.
- 종결은 `RECONCILE`과 배타다. 작업 시작 잠금 아래에서 확인과 종결을 한 트랜잭션으로 한다.
- 대사의 "열린 이슈" 묶음에 `CLOSED`를 더했다(`SOURCE_CONFLICT`는 그대로 뺀다). 4b는 파일 도착에 따른 재평가를 열린 대기 이슈에 맡겼는데(4b 설계 5.8), 사람이 그 이슈를 닫으면 재평가가 끊긴다. 예를 들어 `PAYOUT_UNVERIFIED`를 닫은 뒤 그 그룹의 새 행이 없는 최종본이 오면, 지급 대상액과 수수료를 한 번도 비교하지 않은 채 최종본 적재 조건만 채워진다.

#### 해시

회차의 해시는 아래 텍스트의 UTF-8 바이트에 대한 SHA-256(소문자 16진수 64자)이다. 모든 줄은 LF로 끝난다.

```
PAYMENTLAB-SETTLEMENT-SNAPSHOT/1
RUN|{businessDate}|{revision}|{policyVersion}
G|{provider}|{payoutGroupId}|{expectedDate}|{payoutStatus}|{purchaseSum}|{refundSum}|{ourNet}|{feeRate}|{ourFee}|{payoutNet}|{payoutFee}|{payoutGross}|{expectedDeposit}|{closedIssueCount}
L|{externalAcquisitionId}|{requestId}|{kind}|{resultAmount}|{requestAmount}|{counted}|{exclusion}
A|{adjustmentRef}|{provider}|{payoutGroupId}|{externalAcquisitionId}|{amount}|{reason}
```

- 순서: `G` 줄은 (`provider`, `payoutGroupId`)의 UTF-8 바이트 순이다. 각 `G` 줄 바로 뒤에 그 그룹의 `L` 줄이 `externalAcquisitionId`의 바이트 순으로 온다. `A` 줄은 그 뒤에 `adjustmentRef`의 바이트 순으로 온다.
- 값: 날짜는 `YYYY-MM-DD`, 정수는 구분 기호 없는 10진수(음수는 `-`), `feeRate`는 소수 여섯 자리(`0.015000`), `counted`는 `1`·`0`, 비어 있는 값은 빈 문자열이다.
- 문자열 값 안의 `\`, `|`, LF, CR은 `\\`, `\|`, `\n`, `\r`로 바꾼다.
- 자동 증가 ID, 시각, 실행자, 대상 테이블의 내용(제외 기록 포함)은 넣지 않는다.
- 형식을 바꾸면 첫 줄의 번호를 올린다. 저장한 해시는 다시 계산하지 않는다.

#### 조정

- 대상 그룹은 `CLOSED` 회차의 그룹 항목이어야 한다. 마감되지 않은 그룹의 차이는 조정이 아니라 이슈로 다룬다.
- 조정은 대사 판정, 이슈 상태, 결제·포인트 상태를 바꾸지 않는다. 대상 항목과 그 회차의 해시도 바꾸지 않는다.
- 조정은 바꾸거나 지우지 않는다. 잘못 넣은 조정은 반대 부호의 조정을 하나 더 기록해 상쇄한다. 금액은 0과 `Long.MIN_VALUE`가 아니어야 한다.

#### 설계서에 없던 것을 구현하며 정한 것

- 운영 명령(정책 등록, 조정 기록, 수동 종결, 포기)과 마감의 준비 트랜잭션은 첫 문장으로 작업 시작 잠금(`JobStartLock`)을 잡고 `READ_COMMITTED`로 돈다. 시각은 잠금을 잡은 뒤에 구한다. 실행기의 작업 시작도 같은 잠금을 쓰도록 옮겼다.
- 선행 조건을 채우지 못한 마감의 실행 기록은 `FAILED`로 남는다. 409 응답의 `unmet`은 `ClosePreconditionReader.Unmet`의 선언 순서다.
- 정책 버전의 "같은 내용" 판정에 사유와 실행자를 넣지 않는다. 적용 시작일과 요율만 비교한다.
- 요율의 자릿수는 적힌 자릿수로 센다(`0.0150000`은 일곱 자리라 400, `1e-2`는 받는다).
- 정책은 설정된 결제사(`payment.gateway.providers`)만 받는다.
- `settlement_item.adjustment_id`에는 외래키를 두지 않았다. `settlement_adjustment.target_item_id`와 순환한다.
- 감사 로그의 `action` / `target_type`은 `REGISTER_FEE_POLICY` / `FEE_POLICY_VERSION`(대상 ID는 등록 순서 `seq`), `CLOSE_ISSUE` / `RECONCILIATION_ISSUE`, `ABORT_SETTLEMENT_CLOSE` / `SETTLEMENT_RUN`, `RECORD_ADJUSTMENT` / `SETTLEMENT_ADJUSTMENT`다. 상태를 바꾸지 않은 재전송은 남기지 않는다.
- 마감 실행 요약의 키는 `settlementRunId`, `revision`, `candidates`, `included`, `excluded`, `adjustments`, `lines`다. 회차를 만들지 않으면 `settlementRunId`와 `revision`이 없다. 이어 간 실행도 첫 청크 전에 같은 키를 저장한다.
- 정책 버전 컬럼(`settlement_policy_version.version`, `settlement_fee_rule.version`)의 정렬을 `utf8mb4_0900_bin`으로 바꿨다. 대소문자만 다른 버전은 다른 버전이다.
- `SqlFailureSummary`의 제약 이름 표에 `uk_settlement_policy_version_active`를 남겼다. `SqlFailureSummaryTest.allowListMatchesConstraintsDefinedInMigrations`가 모든 마이그레이션의 CONSTRAINT 정의를 표와 정확히 비교하고 DROP을 보지 않기 때문이다(V11이 그 제약을 지웠다).
- `settlement.domain`의 새 엔티티는 `settlement.application` 타입을 인자로 받지 않는다. 문자열과 도메인 안의 값 레코드(`SettlementItem.GroupValues`, `SettlementItemLine.Values`)를 받는다.
- 마감의 승인 키 조회는 대사의 `ReconcileTargetReader.findAuthKeys`를 그대로 부른다. "대사가 원장과 함께 평가하는 키"가 한 곳에만 있어야 마감이 승인 단계의 미해결 이슈를 놓치지 않는다.
- 후보 조회(`GET /closes/candidates`)는 오늘 영업일도 400이다(마감과 같은 조건).
- `GET /adjustments`의 `provider`·`payoutGroupId`도 POST와 같은 규칙으로 검증한다. 마감되지 않은 그룹은 빈 목록이다.
- 조정 금액 `Long.MIN_VALUE`는 400이다. 조정은 반대 부호의 조정으로 상쇄하는데(설계 5.8) 이 값의 반대 부호는 `long`에 없다. 계획서 Review Focus 3의 "`-9223372036854775808`은 201"과 다르게 했다.

#### 고친 테스트

4a·4b 테스트에서 고친 것은 다음과 같다. 이슈 유형·상태·건수의 기대는 바꾸지 않았다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `SettlementMigrationTest`의 `v10FailsAndChangesNothingWhenLoadingFileExists`, `v10FillsCompletenessOfExistingFiles`, `v10SeedsOneActivePolicyWithBothProviders` | 마이그레이션 대상 버전을 10으로 고정 | V11이 활성 표시를 지운다 |
| `SettlementSchemaTest.onlyOnePolicyVersionCanBeActive` | 삭제 | 활성 표시가 없어졌다 |
| `FeePolicyReaderTest`의 `readsSeededActiveVersion`(`seedAppliesToEveryDate`로 대체), `missingProviderHasNoRate`, `noActiveVersionMeansNoRuleForEveryProvider`(`dateBeforeEveryVersionHasNoPolicy`로 대체) | 적용 시작일 기준 | 정책을 읽는 방식이 바뀌었다 |
| `DepositReconcileTest.noActivePolicyRaisesFeeMismatchNotFailure` → `noApplicablePolicyRaisesFeeMismatchNotFailure` | 준비를 적용 시작일 기준으로 | 위와 같다 |
| `DepositReconcileTest`(`unresolved` 도우미, `repeatedReconcileKeepsRowsAndFirstSeen`, `recordsLoadedBeforeV10ConflictAndLeaveGroupUnmatched`), `AcquisitionReconcileTest.rejectedThenAcquiredAndReverseOrderEndTheSame`, `OpsSettlementApiTest`의 `unresolvedIssues` 단언 | 미해결을 `WAITING`·`OPEN`으로 판별 | `CLOSED`가 생겨 "`RESOLVED`가 아님"이 미해결이 아니게 됐다 |
| `IssueRecorderTest.absentTypeIsLeftUntouched` | 리포지토리 메서드 이름 | `CLOSED`를 함께 모으는 메서드가 됐다 |
| `ReconcileTargetsTest`의 `issue` 도우미 | `CLOSED` 준비 추가 | 새 상태 |
| `IntegrationTest` | 새 테이블을 비우고 수수료 정책을 시드로 되돌린다 | 테스트 격리 |
| `SettlementAcceptanceTest` | 클래스에 청크 크기 1과 `SettlementHooks` 스파이 | 4c 시나리오. 기존 시나리오의 기대는 그대로다 |

4c 안에서 앞 작업이 더했다가 뒤 작업이 고친 테스트는 다음과 같다. `InsertOnlyEntitiesTest.insertOnlyEntitiesHaveNoUpdatableColumnOrMutator`(52d5179에서 대상 엔티티 `SettlementItem`·`SettlementItemLine` 추가), `ReconcileJobTest.onlyClosedRunItemsExcludeGroupFromReevaluation`(`PREPARED` 회차에서는 대사를 시작할 수 없어 앞 절반을 평가 대상 수집으로 확인), `ReconcileJobTest.unresolvedOf`(미해결 판별식), `OpsSettlementApiTest.closeSettlementJobIs400UntilConnected`(삭제하고 `OpsSettlementCloseApiTest.closeSettlementJobValidation`으로 대체).

#### 알려진 한계(4c에서 고치지 않음)

- 확정 내용의 불변을 DB 트리거로 강제하지 않는다. 코드 구조(삽입만 하는 엔티티)와 테스트로 지킨다.
- 조정을 대사의 예상 금액에 반영하지 않는다.
- 그룹 밖 청구(상쇄 쌍, 거절)는 스냅샷에 나오지 않는다.
- 금액이 없는 유형의 이슈는 수동 종결 뒤 `detail`만 달라져서는 다시 열리지 않는다.
- 합산이 넘친 그룹과 요율이 없는 그룹은 마감할 수단이 없다. 요율은 버전을 등록하면 풀린다.
- 조정의 대상과 수동 종결하는 이슈의 관계를 검증하지 않는다.
- 수동 종결한 이슈의 단위는 그 뒤의 모든 대사에서 다시 평가되므로 종결이 쌓일수록 대사가 보는 단위가 는다. Phase 5에서 측정한다. (Phase 5c에서 측정: 10만 건에 수동 종결 이슈 1만 건이 쌓인 대사 15.94초, 최장 lease 간격 2.02초. 다시 평가하는 구조는 그대로다.)
- 정책 버전을 등록하면 다음 대사가 그 시작일 이후의 미마감 그룹 전부를 다시 평가한다. 오래된 시작일로 소급하면 그만큼 많다.
- 4a의 "마지막 대사 뒤에 바뀐 청구" 수집은 지금처럼 마지막으로 성공한 대사의 시작 시각을 쓴다.
- 준비 트랜잭션이 그 영업일의 후보 전부와 딸린 이슈를 한 번에 읽는다. 후보 조회도 같은 코드이고 페이지가 없다. 큰 영업일의 성능은 Phase 5에서 측정한다. (Phase 5c에서 측정: 10만 건의 마감 준비 6.05\~6.56초(관측 간격을 더한 상한). 읽기는 500건씩 묶었고 페이지는 여전히 없다.)
  - 준비 트랜잭션은 작업 시작 잠금을 쥔 채 후보 전부를 평가한다. 그동안 모든 정산 작업의 시작과 운영 명령 네 가지(정책 등록, 조정, 수동 종결, 포기)가 그 잠금을 기다리고, InnoDB 잠금 대기 시간을 넘기면 409가 아니라 500이 된다. (Phase 5c에서 측정: 10만 건의 마감 준비 6.05\~6.56초(관측 간격을 더한 상한)로 잠금 대기 한도 50초보다 짧다. 구조는 그대로다.)
  - 원천 상충 이슈 조회(`GroupIssueReader`)는 접두마다 `reconciliation_issue`를 `LEFT(source_ref, …)`로 훑어 인덱스를 쓰지 못한다. 접두 수는 그룹당 1 + 구성 거래 수 + 거래 내역 행 수다. 범위 조건(`stage = ? AND source_ref >= ? AND source_ref < ?`)으로 바꾸는 것은 Phase 5의 측정과 함께 본다. (Phase 5c에서 해소: 결제사와 원천 종류마다 범위 조건 하나로 읽는다.)
  - 준비 중에는 lease가 트랜잭션을 시작할 때 한 번만 연장된다(`RunGuard.requireOwned`). 준비가 lease보다 길면, 잠금을 기다리던 수동 종결·포기의 만료 실행 중단 처리가 살아 있는 마감 실행을 `ABANDONED`로 만들 수 있다. 수동 종결이었다면 회차는 `PREPARED`로 남아 다시 실행하면 이어 간다. 포기였다면 중단 처리에 이어 그 회차가 포기된다. (Phase 5c에서 해소: 준비·청크·청구 생성 트랜잭션이 커밋 직전에 lease를 다시 연장한다.)
- 조정 목록은 조정마다 들어간 회차를 따로 읽고, 확정 항목 상세의 조정 수에는 상한이 없다.
- 미완료 회차가 있는 동안 청구·적재·대사가 멈춘다. 이어 가거나 포기해야 풀린다. 자동으로 이어 가는 것은 4d의 스케줄 실행과 함께 본다. (4d에서 해소: 스케줄을 켜면 주기가 이어 간다. 포기는 여전히 사람이 한다.)
- 4b의 이월(지급 보류의 해제, 음수 지급의 상계, 입금 반환, 달력, 다중 가맹점·통화·계좌, 부분 취소, 최종본이 빠뜨린 행)은 그대로다.
- 4c와 별개인 Phase 3의 미해결 관찰: `OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`가 4c 작업 중 전체 실행에서 두 번, 그 클래스만 세 번 돌렸을 때 한 번 `point_lot` 삽입 교착으로 실패했다. 4c는 적립 경로를 바꾸지 않았고 원인은 조사하지 않았다.

#### 이월

- **Phase 4d**: 스케줄·비동기 실행, 결제사가 응답하지 않을 때 청구 작업을 멈추는 것, `LOADING`·`REJECTED` 파일의 해제 수단, `RunLostException`의 응답 코드. (4d에서 해소: 구현했다.)
- 지표와 10만 건 배치 측정 → Phase 5. (지표는 Phase 5b에서 해소. 10만 건 측정은 5c로 이월.) (Phase 5c에서 10만 건을 측정했다.)
- 잘못 실패 처리된 승인의 환불, 이상 예약 해제, 보상 취소의 운영 조치 API → 그 뒤의 별도 단계(사용자 결정).

#### 설계·계획 리뷰

- 설계서는 Codex 리뷰 3회에서 모두 FAIL이었고, 지적 12건(높음 2·중간 6·낮음 4)을 전부 반영했다. 기각은 없다. 3회차의 수정 2건은 다시 검증하지 않았다.
- 구현 계획서는 Codex 리뷰 3회에서 모두 FAIL이었다(1회차 높음 4·중간 6·낮음 2, 2회차 중간 3·낮음 3, 3회차 중간 1·낮음 2). 전부 반영했고 기각은 없다. 3회차의 수정 3건은 다시 검증하지 않았다.
- 구현: 1회차 FAIL(높음 0, 중간 2, 낮음 3), 전부 반영(V11의 버전 값 맞춤, 수동 종결·조정 응답을 명령 트랜잭션 안에서 조립, 오류 코드 우선순위 문서화, 조정 금액 `Long.MIN_VALUE` 거부). 2회차는 PASS(낮음 2건)였다. README의 중단 시점 설명(준비 커밋 전과 후의 구분)은 고쳤고, 수동 종결·조정 응답의 트랜잭션 경계를 지키는 회귀 테스트(응답 조립이 실패하면 명령과 감사 로그가 함께 롤백되는지)는 더하지 않았다. 2회차 뒤의 이 문서 수정은 Codex가 다시 보지 않았다.

### Phase 4d 스케줄·비동기 실행 결정 (2026-12-25)

설계: `docs/superpowers/specs/2026-12-25-phase4d-schedule-async-design.md`. Mock은 바꾸지 않았다.

#### 사용자 결정 (2026-12-25)

| 정한 것 | 선택 | 배제한 것과 이유 |
|---|---|---|
| 자동 실행의 범위 | ⑥ 마감까지 스케줄이 실행한다. 미해결 건은 4c가 건별로 제외한다. 비용은 대기 중인 조정이 다음 자동 마감에 검토 없이 들어가는 것이다 | ⑤까지만 자동: 매일 누군가 ⑥을 실행해야 한다 |
| 밀린 날 | 영업일마다 행을 두고 끝나지 않은 영업일을 오래된 순서로 다시 시도한다. 거슬러 볼 상한을 둔다 | 어제 하루만: 실패한 단계가 다시 시도되지 않고, 과거 영업일의 남은 그룹은 사람이 마감해야 한다 |
| ①이 끝나지 않았을 때의 ③ | 끝났을 때만 진행하고, 설정한 기한이 지나면 진행한다. 늦어진 건은 `ACQUISITION_LATE`로 드러난다 | 기한 없이 기다리기: 청구 한 건이 그 결제사의 정산 전체를 세운다. 미확정이 남아도 진행: 응답 하나를 잃은 것만으로 늦은 매입이 생긴다 |
| 다음 단계를 아는 방법 | 데이터의 현재 상태에서 빠진 단계를 유도하고, 영업일 행에는 유도할 수 없는 것만 둔다 | 단계 상태를 저장하는 상태 기계: 수동 실행이 단계 행을 바꾸지 않아 실제와 어긋난다. Spring Batch·Quartz: 실행 기록이 두 벌이 된다 |

#### 작성자가 정한 것

대화에서 제안으로 보였고 이의가 없었던 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 결제사 격리 | 한 결제사의 단계가 실패해도 다른 결제사의 단계와 ⑤⑥을 실행한다 | 4c의 건별 제외 덕에 빠진 결제사의 그룹만 제외되고 다음 회차가 확정한다 |
| 미완료 회차 | 스케줄은 이어 가기만 한다. 포기는 사람만 한다 | 포기는 판단이다 |
| 수동 실행과 겹칠 때 | 배타에 걸리면 실패로 세지 않고 다음 주기에 다시 본다 | 사람이 실행 중인 것을 장애로 다루지 않는다 |
| 비동기 | `POST /jobs`는 동기가 기본이고 요청이 고르면 202다 | 기존 인수 테스트와 절차가 동기 응답의 `counts`를 읽는다 |
| 청구 작업 중단 | 응답을 받지 못한 청구가 연속 N건이면 남은 건을 보내지 않고 실패로 끝낸다 | 4a가 넘긴 것이다. 체인이 다음 시도에 다시 보낸다 |
| 원천 파일 해제 | "재검증" 명령 하나가 `LOADING`과 `REJECTED`를 다룬다. 저장한 원본을 지금의 규칙으로 다시 판정한다 | 닫힌 영업일의 파일은 늘 같은 바이트라 다시 받아도 저장된 거부 사유가 돌아온다 |
| 실행 소유를 잃은 작업 | 409와 전용 코드 | 다시 실행하면 되는 상태다 |

설계서를 쓰며 정했고 대화에서 다루지 않은 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 스케줄의 기본값 | 꺼져 있다. 켜려면 시작 영업일을 반드시 준다 | 기존 데이터가 있는 DB에서 켜는 순간 과거 영업일을 자동으로 마감하지 않게 한다 |
| ①의 판정 단위 | 그 영업일 구간에 생긴 카드 원장의 청구만 본다 | 풀리지 않는 청구 한 건이 그 뒤 모든 영업일의 ③을 기한까지 미루지 않게 한다 |
| 재시도 간격 | 영업일 단위로, 끝나지 않을 때마다 두 배(상한 있음) | 실패한 실행 하나가 마감 선행 조건에 걸려 대사를 한 번 더 부른다. 간격이 없으면 대사가 주기마다 돈다 |
| 막힌 적재 단계 | 다시 실행해도 같은 결과일 단계는 실행하지 않는다. 파일 행의 사실로 판정한다 | 같은 실패를 되풀이해 실행하지 않는다 |
| 닫힘의 근거 | 파일 행에 내려받은 시각을 남기고, 지급 예정을 내려받은 적이 있어야 닫힌 것으로 본다 | 업로드한 지급 예정 파일은 결제사의 영업일을 닫지 않는다 |
| 주기 도중의 미완료 회차 | ⑥이 준비만 하고 실패하면 주기를 끝내고 이어 가기의 첫 실패로 적는다 | 그 뒤의 단계는 409다. 뒤 영업일의 실패로 세면 회차가 풀린 뒤에도 그날들이 밀린다 |
| 미완료 회차가 있을 때의 후보 평가 | 믿지 않는다. 영업일을 끝난 것으로 바꾸지 않고 주기를 끝낸다 | 준비만 된 회차의 항목도 후보에서 빠지고, 포기되면 후보로 돌아온다 |
| 이어 가기의 대상 | 읽은 회차의 ID를 넘겨 그 회차만 이어 간다 | 그 사이 포기되면 기존 마감 작업은 새 회차를 준비해, 스케줄 범위 밖 영업일을 마감할 수 있다 |
| 실패 사유의 저장 | 실행 기록에 실패 코드와 실패 상세 컬럼을 더한다 | 비동기·스케줄 실행은 HTTP 응답이 없다 |
| 중단이 세는 것 | 응답을 받지 못한 것만 센다 | 멈추는 목적은 건마다 timeout을 기다리지 않는 것이다 |
| 청구의 전송 순서 | 보낸 적 없는 청구를 먼저, 그다음 미확정 청구를 마지막 전송이 이른 순서로 보낸다(4a는 ID 순) | ID 순이면 계속 응답이 없는 오래된 청구 N건이 매 실행을 맨 앞에서 멈춰 뒤의 청구가 전송되지 않는다 |
| 스케줄의 실행자 값 | `system:scheduler` | 운영자 ID의 형식은 `[A-Za-z0-9_-]{1,64}`라 `:`이 든 값은 겹칠 수 없다 |
| 재검증과 다른 `LOADING` 파일 | 재검증도 같은 종류·출처의 `LOADING` 파일을 먼저 끝낸다. 끝낼 수 없으면 대상 파일을 건드리지 않는다 | 이 규칙이 깨지면 넣다 만 행을 지울 때 `LOADED` 파일이 기대는 레코드가 사라진다 |
| 며칠 밀린 청구 | 따라잡기는 판정을 바꾸지 않는다. 늦은 매입은 `ACQUISITION_LATE`로 드러나고 수동 종결이 필요하다 | 매입 영업일은 결제사가 정하고, 늦은 매입을 이슈로 드러내는 것은 4a의 결정이다 |
| 끝난 영업일 | 다시 보지 않는다 | 주기의 읽기를 줄인다 |
| 비동기 실행기의 포화 | 실행 기록을 만들지 않고 503 | 대기열에 쌓인 채 죽으면 202를 받은 요청이 기록 없이 사라진다 |
| 중단된 파일의 넣다 만 행 | 재검증에서 거부되면 지운다 | 한 번도 대사에 보인 적이 없고, 남기면 뒤 파일의 같은 행이 보이지 않는 행에 "중복"으로 묶인다 |

#### 단계의 판정과 실행

판정은 모두 읽기이고 사실만 본다. 실행 기록의 실패 코드, 작업의 반환값과 예외는 단계의 끝남·막힘을 정하지 않는다. P는 결제사, D는 영업일이다.

| 단계 | 끝났다 |
|---|---|
| ① 청구 | P·D의 `SUBMIT_ACQUISITION`이 `SUCCEEDED`로 하나 이상 있고(사람이 실행한 것도 센다), D의 구간에 생긴 P의 카드 원장마다 청구가 있으며 그 청구가 `CREATED`·`UNKNOWN`이 아니다 |
| ② 거래 내역 | (`TRANSACTIONS`, P, D)의 `LOADED` 파일이 있다 |
| ③ 지급 예정 | (`PAYOUTS`, P, D)의 `LOADED` 파일이 있고 P의 D가 닫혔다 |
| ④ 매입 결과 | (`ACQUISITIONS`, P, D)의 `LOADED`이고 최종본(`FINAL`)인 파일이 있다 |

- ①에 성공한 실행을 요구하는 이유: 원장이 없는 날은 뒤 조건이 저절로 참이다. 그런 날에도 ①을 한 번 실행해야 앞선 영업일의 미확정 청구가 날마다 다시 보내진다.
- ①이 D 구간의 원장만 보는 이유: 더 오래된 미확정 청구는 그 청구의 영업일이 맡는다. 미뤄진 취소 원장도 "청구 없는 원장"이라 끝나지 않은 것이다.
- **①의 기한**은 `D의 끝 + settlement.schedule.submit-wait`이고 그 시각부터 지난 것이다. 지나면 ①은 넘어감(`WAIVED`)이다. 더 시도하지 않고 ③을 막지 않는다. 남은 미확정 청구는 뒤 영업일의 ①이 보낸다.
- **닫힘의 근거**: P의 지급 예정 파일 가운데 영업일이 D 이상이고 `downloaded_at`이 있는 것이 하나라도 있다(상태를 가리지 않는다. 받은 파일을 거부했어도 결제사의 영업일은 닫혔다). 업로드한 파일은 `LOADED`여도 근거가 아니다. 업로드는 결제사를 닫지 않으므로 그것을 ③의 끝으로 보면 ④가 최종본을 받지 못하고 앞선 영업일의 ①을 기다리는 보호가 풀린다.

**막힘**(②③④. 끝나지 않았는데 다음 가운데 하나면 실행하지 않는다)

| 사유 | 조건 |
|---|---|
| `REJECTED_FILE` | (종류, P, D)에 `REJECTED`이고 `downloaded_at`이 있는 파일이 있다 |
| `STUCK_LOADING_FILE` | (종류, P)에 `LOADING`이고 `reject_reason`이 있는 파일이 있다(영업일을 가리지 않는다) |

- 실행 기록이 아니라 파일 행으로 판정하는 이유: 적재 실행 하나가 두 영업일의 파일을 받고 먼저 만난 실패 하나만 던지므로 실패 코드로는 어느 파일이 왜 실패했는지 가릴 수 없다.
- 업로드해서 거부된 파일은 `downloaded_at`이 없어 막지 않는다. 사유가 없는 `LOADING` 파일(적재 도중에 죽은 것)은 다음 적재가 끝내므로 막힘이 아니다.
- "끝났다"가 먼저다. 내려받은 지급 예정 파일이 거부됐어도 고친 파일을 업로드해 `LOADED`가 되면 ③은 끝난 것이다.

**실행 조건**(결제사마다 위에서부터)

| 단계 | 실행한다 |
|---|---|
| ① | 끝나지 않았고 기한이 지나지 않았다 |
| ② | 끝나지 않았고 막히지 않았다 |
| ③ | 끝나지 않았고 막히지 않았다. 그리고 P의 D가 이미 닫혔거나, (가) D의 ①이 끝났거나 넘어감이고 (나) `start-date` 이후이고 D보다 앞선 영업일 가운데 "①이 끝나지도 넘어가지도 않았고 그날이 닫히지 않은 날"이 없다 |
| ④ | 끝나지 않았고 막히지 않았다. 그리고 D의 ③이 끝났다 |

- ③의 (가)(나)는 "닫아도 되는가"다. 이미 닫힌 날은 내려받아도 더 닫히는 것이 없어 묻지 않는다. (나)가 있는 이유는 `IMPORT_PAYOUTS(D)`가 D 이하의 영업일을 모두 닫기 때문이다. `submit-wait`가 하루보다 길 때만 걸린다.
- ①이 넘어감인 채로 ③을 실행하면 실행 사유가 `일별 체인 {D}: 청구 미완, 기한 경과`이고 WARN 로그가 남는다.
- ④를 ③ 뒤로 묶는 이유: ③ 앞의 ④는 `PARTIAL`을 적재해 `PAYOUT_UNVERIFIED` 대기를 만든다.
- **⑤ 대사**는 마감 선행 조건(`NO_RECONCILE_OF_DATE`, `JOB_AFTER_RECONCILE`, `UNRECONCILED_FILE`, `UNRECONCILED_POLICY`) 가운데 하나라도 걸리면 실행한다. "D의 성공한 대사가 없다"가 첫째 조건이라 선행 조건만 보면 된다.
- **⑥ 마감**은 4c의 후보 평가를 읽어 선행 조건이 비었고, 미완료 회차가 없고, 포함될 그룹이나 대기 중인 조정이 있으면 실행한다.
- **영업일이 끝났다(`DONE`)**: 결제사마다 ①이 끝났거나 넘어감이고 ②③④가 끝났다. 선행 조건이 비었고, 미완료 회차가 없고, 후보가 하나도 없고, 대기 중인 조정이 없다.
- 끝나지 않았으면 시도 횟수를 올리고 `지금 + min(retry-min × 2^(횟수−1), retry-max)`에 다시 본다. 이슈를 기다리는 날은 단계가 모두 끝나 있어 읽기만 한다.
- 시작이 배타에 걸리면(바쁨) 그 영업일의 시도를 멈춘다. 그 시도에서 예외로 끝난 단계가 있었거나, 부른 ①~④ 가운데 다시 판정해도 여전히 `RUN`인 것이 있으면 실제 시도로 보고 횟수를 올려 재시도 간격을 둔다. 둘 다 아니면 횟수를 올리지 않고 다음 주기에 다시 본다. 그 밖의 단계 실패는 잡아서 로그를 남기고 다음 단계로 간다.

#### 미완료 회차

- 주기의 첫 단계다. `PREPARED` 회차가 있으면 다른 일을 하기 전에 그 회차를 이어 간다. 그 영업일의 행이 없거나 `DONE`·`EXPIRED`여도 실행한다(회차가 남으면 청구·적재·대사가 모두 409다). 실패하면 그 주기를 끝내고 같은 간격 규칙으로 다시 시도하며, 다음 시도 시각 전의 주기는 아무것도 하지 않는다. 재시도 상태는 회차 ID에 묶여 있고, 지우는 것은 스케줄의 이어 가기가 그 회차를 확정했을 때뿐이다. 사람이 확정했거나 포기해 없어진 회차의 값은 행에 남지만 다른 회차에는 적용되지 않는다. 포기는 하지 않는다.
- 이어 가기는 읽은 회차만 이어 간다. 마감 실행의 시작 트랜잭션(작업 시작 잠금 아래, 배타 검사 뒤)에서 그 ID의 회차가 여전히 `PREPARED`인지 확인하고, 아니면 실행 기록을 만들지 않고 돌아온다. 확인을 통과하면 그 실행이 끝날 때까지 회차가 포기되지 않는다.
- ⑥을 실행한 뒤에 `PREPARED`가 남았으면 주기를 거기서 끝낸다. 실패한 그 영업일의 마감이 남긴 것이면(마감이 예외로 끝났고, 회차의 영업일이 같고, 회차를 준비한 사람이 `system:scheduler`다) 그 영업일의 횟수를 올리고 이어 가기의 첫 실패로 적는다. 그 밖의 회차(사람이 준비한 것, 다른 영업일의 것)가 남았으면 횟수와 이어 가기 실패를 건드리지 않는다. 마감이 시작하지 못했으면 바쁨의 규칙을 따른다.
- 단계의 시작이 `SETTLEMENT_CLOSE_IN_PROGRESS`에 걸리면 주기를 끝낸다. 횟수는 바쁨과 같은 규칙이다(앞서 예외로 끝난 단계가 있었거나 부른 ①~④가 여전히 `RUN`일 때 올린다).
- 후보 평가와 미완료 회차 확인은 한 읽기 트랜잭션(REPEATABLE READ)에서 한다. 항목은 회차가 `PREPARED`인 동안에도 청크마다 커밋되어 "후보가 없다"가 확정을 뜻하지 않는다.

#### 주기와 lease

- 주기는 전용 스레드 하나에서 앞 주기가 끝난 뒤 `poll-interval`마다 돈다. 공용 스케줄 스레드(정책 갱신, 복구)를 쓰지 않는다.
- 주기는 `settlement_schedule_state`의 lease를 잡고, 작업을 부를 때마다 연장하고, 끝나면 놓는다. 다른 인스턴스가 쥐고 있으면 아무것도 하지 않는다. 연장에 실패하면(다른 주기가 가져갔으면) 그 작업을 부르지 않고 영업일 행과 재시도 상태를 둔 채 주기를 끝낸다. 만료됐어도 아무도 가져가지 않았으면 연장하고 계속한다.
- **안전은 lease에 기대지 않는다.** lease가 만료돼 두 주기가 겹쳐도 같은 작업은 배타에 걸려 한쪽이 바쁨이 되고, 판정은 사실만 보며 사실은 한 방향으로만 바뀐다(확정된 청구는 미확정으로 돌아가지 않고 `LOADED` 파일은 `LOADED`로 남는다). 다만 ①의 "청구 없는 원장이 없다"는 `D의 끝 + start-delay` 뒤에는 D의 시각을 가진 원장이 새로 커밋되지 않는다는 전제에 기댄다(원장의 시각은 커밋이 아니라 만들 때의 값이다). `start-delay`는 결제 트랜잭션이 커밋되는 데 걸리는 최대 시간보다 길어야 한다. 인스턴스가 여럿이면 결제 인스턴스와 스케줄 인스턴스 사이의 시계 차이도 `start-delay`에 포함해야 한다. 영업일 행의 쓰기는 읽은 시도 횟수와 상태를 조건으로 단 한 문장이다(만료만 상태만 본다. 구간 밖으로 나간 날은 시도 횟수와 무관하게 만료한다).
- `settlement.schedule.enabled`가 거짓(기본)이면 스케줄 빈을 만들지 않는다. 주기 한 번을 실행하는 컴포넌트는 항상 있다. 앱이 내려갈 때 돌던 주기는 기다리지 않는다.
- 스케줄이 실행한 작업의 실행자는 `system:scheduler`다. 운영자 ID는 `[A-Za-z0-9_-]{1,64}`라 사람의 실행과 겹치지 않는다.
- 하루 넘게 밀린 청구는 늦은 매입으로 드러난다. 따라잡을 때 오래된 영업일의 ①은 넘어감이라 그날들의 원장은 뒤 영업일의 ①이 청구하고, 그 건이 든 그룹은 `ACQUISITION_LATE`를 수동 종결해야 확정된다. ①이 제때 돌았고 뒤 단계만 밀렸으면 사람 없이 끝난다.

#### 청구 작업의 중단

- **센다**: 보냈고 응답을 받지 못한 청구(연결 실패, timeout). **0으로 되돌린다**: 응답을 받은 청구(해석할 수 없는 응답 포함). **세지도 되돌리지도 않는다**: 보내지 않은 청구(이미 확정, 상쇄).
- 연속 건수가 `settlement.submit.halt-after-unresponsive`(기본 5)에 닿으면 남은 청구를 보내지 않고 `FAILED`·`SETTLEMENT_PROVIDER_UNRESPONSIVE`로 끝낸다. 보낸 청구의 결과와 건수는 이미 커밋돼 있고, 보내지 않은 청구는 그대로다.
- 전송 순서를 4a의 ID 순에서 바꿨다. 보낸 적 없는 청구를 ID 순으로, 그다음 미확정 청구를 `submitted_at`이 이른 순서로 보낸다. 방금 보낸 청구가 다음 실행의 맨 뒤로 간다.

#### 비동기 실행과 실패 코드

- `POST /jobs`의 `async`는 JSON의 `true`·`false`만 받는다(생략과 `null`은 동기). 참이면 검증과 시작 트랜잭션까지 요청 스레드에서 하고 본문은 비동기 실행기에서 돈다. 202, `Location`은 `/v1/ops/settlement/job-runs/{runId}`, `status`는 `RUNNING`, `counts`는 비어 있다. 400과 시작의 409는 바로 답하고, 본문의 실패는 실행 기록에만 남는다.
- 실행기의 여유(`settlement.job.async-threads`, 기본 2, 대기열 없음)는 **시작 트랜잭션 전에** 잡는다. 실행 행을 만든 뒤에 거절하면 돌지 않을 행이 `RUNNING`으로 남는다. 여유가 없으면 503 `SETTLEMENT_ASYNC_BUSY`다.
- 실행 행을 만든 뒤 실행기가 작업을 거부하면(앱이 내려가는 중) 그 실행을 `FAILED`·`INTERNAL_ERROR`로 적고 예외를 다시 던진다.
- 실행이 `FAILED`가 되면 동기·비동기·스케줄 모두 `failure_code`를 적는다. `SUCCEEDED`·`ABANDONED`에는 적지 않는다.

  | `failure_code` | 때 |
  |---|---|
  | `SETTLEMENT_SOURCE_UNAVAILABLE` | 결제사에서 파일을 받지 못했다 |
  | `SOURCE_FILE_REJECTED` | 파일이 검증을 통과하지 못했다(선완료의 재파싱 거부 포함) |
  | `SETTLEMENT_PROVIDER_UNRESPONSIVE` | 청구 작업의 중단 |
  | `SETTLEMENT_CLOSE_NOT_READY` | 마감의 선행 조건을 채우지 못했다 |
  | `INTERNAL_ERROR` | 그 밖의 모든 예외 |

- 409 `SETTLEMENT_RUN_LOST`는 소유를 잃은 것을 **쓰기가 알아챘을 때**의 응답이다. 소유를 잃은 뒤 본문이 자기 이유로 실패하면 응답은 그 실패의 코드이고, 실행 기록은 실패 코드 없는 `ABANDONED`로 남는다(`GET /job-runs/{id}`로 확인한다).

- `failure_detail`은 파일에 관한 두 코드에만 있다. 실패한 파일마다 `date={영업일} reason={이름} file={파일 ID} phase={PRECOMPLETION|REVALIDATION}`를 `;`로 잇는다. `file`은 파일 행이 있을 때만, `phase`는 선완료·재검증일 때만 적는다. 255자를 넘기는 항목부터 버린다. 사유가 정해진 이름의 모양(`[A-Z0-9_]{1,40}`)이 아니면 `OTHER`다. 외부 ID, 금액, 예외 메시지는 넣지 않는다.
- 실행 기록 응답의 `leaseExpired`는 조회 시점에 `RUNNING`이고 lease가 지났으면 참이다. 다음 작업이 시작할 때에야 `ABANDONED`가 되므로 결과를 조회로 기다리는 쪽을 위해 싣는다. 끝났다는 확정은 아니고, 조회는 아무것도 쓰지 않는다.

#### 원천 파일 재검증

`POST /source-files/{id}/revalidate`(본문 `reason` 1~200자)는 그 파일의 종류·출처·영업일의 `IMPORT_*` 실행 하나로 동기로 돈다. 같은 출처의 적재, 대사·마감과 배타이고 미완료 회차가 있으면 409다.

| 파일 상태 | 지금의 규칙으로 다시 파싱 | 하는 일 |
|---|---|---|
| `LOADING` | 통과 | 처음부터 다시 훑어 넣고 `LOADED`. `reject_reason`을 비운다 |
| `LOADING` | 거부 | 그 파일이 넣은 원천 레코드를 지우고 `REJECTED`. 사유를 적고 `completeness`를 비우고 건수를 0으로 |
| `REJECTED` | 통과 | `LOADING`으로 다시 열어 적재해 `LOADED` |
| `REJECTED` | 거부 | 그대로. 사유가 달라졌으면 바꾼다 |
| `LOADED` | — | 409 `SOURCE_FILE_ALREADY_LOADED`. 실행 기록을 만들지 않는다 |

- 대상의 존재와 상태는 시작 트랜잭션 안(작업 시작 잠금 아래, 배타 검사 뒤)에서 확인한다. 상태를 바꿀 수 있는 것은 같은 출처의 적재뿐이고 모두 배타라, 여기서 본 상태가 실행이 끝날 때까지 바뀌지 않는다.
- **선완료**: 대상이 `REJECTED`면 먼저 같은 (종류, 출처)의 `LOADING` 파일을 끝낸다. 그것이 거부되면 대상을 건드리지 않고 실패한다. 운영자가 그 `LOADING` 파일을 먼저 재검증한다.
- **행을 지워도 되는 근거**: 대사·마감·조회는 `LOADED` 파일의 레코드만 읽고, 같은 출처의 다른 파일은 `LOADING` 파일이 끝나기 전에 적재되지 않는다. 그래서 그 행에 "중복"으로 기대는 행이 없다. 지우기와 `REJECTED` 표시는 한 트랜잭션이다. 원본 바이트와 해시, `downloaded_at`은 바뀌지 않는다.
- 감사 로그는 `REVALIDATE_SOURCE_FILE` / `IMPORT_FILE`이고 상태는 그 실행이 본 전후 상태다.

#### 설계서·계획서와 다르게 정한 것

- 도메인은 application을 import하지 않는다. 계획의 시그니처 넷(`SettlementJobRun.fail`, `ImportFile.noteStuck`, `ImportFile.reject`, `ImportFile.changeRejectReason`)은 `RunFailureCode`·`RejectReason` 대신 이름 문자열을 받는다.
- 스케줄러는 빈이 만들어질 때가 아니라 컨텍스트가 다 뜬 뒤에 시작한다(`SmartLifecycle`). 빈 생성과 겹치면 기동이 간격보다 길 때 컨텍스트가 뜨기 전에 주기가 돈다.
- 영업일 행 요약(`last_detail`)에 `;failed={JobType}!{실패 코드}`를 더했다(⑤⑥이 그 시도에서 예외로 끝난 경우. 둘이면 `,`). 없으면 단계가 모두 끝났고 선행 조건이 빈 채 ⑥이 준비에서 실패할 때 요약이 비어 버린다.
- 바쁨은 횟수를 올리지 않는다는 규칙에 예외를 뒀다. 그 시도에서 예외로 끝난 단계가 있었거나, 부른 ①~④ 가운데 다시 판정해도 여전히 `RUN`인 것이 있으면 횟수를 올리고 요약을 적는다(`CLOSE_IN_PROGRESS`도 같고 주기를 끝내는 것은 그대로). 뒤의 조건은 작업이 끝내지 못한 채 정상으로 돌아오는 경우(미확정 청구를 남긴 ① 등)다. 세지 않으면 막은 작업이 끝날 때까지 앞 단계의 실행이 주기마다 쌓여, 설계 2장의 "실패가 이어지는 동안 실행 기록이 간격 없이 쌓이는 것"에 닿는다. 단계의 끝남 판정은 바꾸지 않았다.
- 400 `SOURCE_FILE_REJECTED` 본문에 `reason` 말고 `phase`와 `importFileId`(파일 행이 있을 때)를 싣는다. 다른 중단 파일 때문의 거부를 올린 파일의 거부와 가리기 위해서다.
- 소유를 잃어 끝난 단계는 요약에 `!RUN_LOST`로 적는다. 요약 전용 표시이고 실패 코드(`RunFailureCode`)에는 더하지 않았다(실행 기록은 코드 없는 `ABANDONED`다).
- "영업일이 끝났다"에 "대기 중인 조정이 없다"를 더했다(설계 5.3과 다르다). 없으면 후보 그룹 없이 조정만 있는 날의 마감이 실패해도 `DONE`이 되어 재시도에서 빠진다.
- ⑥이 예외로 끝난 뒤 남은 회차를 실패로 적기 전에 lease를 다시 확인한다. 다른 스케줄 주기가 준비한 회차는 준비자로 가려지지 않는다.
- lease를 잃은 주기는 작업을 부르지 않고 끝낸다. 설계는 lease를 연장한다고만 했다. 안전은 여전히 배타와 조건부 쓰기에 두고, 이것은 다른 주기가 끝낸 영업일에 실행 기록이 더 쌓이지 않게 한다.
- ⑥이 예외로 끝난 뒤 남은 회차는 스케줄이 준비한 것일 때만 그 마감의 실패로 센다. 배타는 실행이 끝나면 풀려, 그 직후 사람이 같은 영업일의 회차를 준비할 수 있다.
- 스케줄러의 `owner`는 시작할 때마다 새로 만든다. 멈췄다 다시 시작해도 아직 도는 앞 주기와 겹치지 않는다.
- 계획에 없던 파일 둘: `settlement/application/RetryIntervals`(재시도 간격 계산), `settlement/batch/ChainDetail`(요약 문자열).

#### 설계서에 없던 것을 구현하며 정한 것

- 게이트웨이의 `Unknown`에 `noResponse`를 더해 무응답을 가린다.
- 실행기가 시작 확인(`startCheck`)을 받는다. 시작 트랜잭션에서 배타 검사와 미완료 회차 검사 뒤에 돌고, 던지면 실행 행이 남지 않는다. 재검증의 대상 확인과 회차 이어 가기가 쓴다.
- 재검증의 감사 로그는 실행이 끝난 뒤 `ops`가 그 실행이 돌려준 전후 상태로 자기 트랜잭션에 남긴다. 대상을 판정했으면 상태가 같아도 남긴다. 404·409·선완료 거부에는 남기지 않는다.
- 이어 가기의 재시도 상태는 회차 ID로 묶는다(`resume_settlement_run_id`). 없어진 회차의 값이 다른 회차에 적용되지 않는다.
- 스케줄러는 `@Scheduled`가 아니라 전용 실행기의 고정 지연을 쓴다. 첫 주기는 `poll-interval` 뒤이고 `owner`는 시작할 때마다 UUID 하나다.
- `async`는 필드 전용 역직렬화기로 엄격하게 받는다. 전역 설정을 바꾸면 기존 API의 동작이 달라진다.
- `chk_settlement_job_run_failure`: `FAILED`가 아닌 실행에는 실패 코드·상세를 둘 수 없다.
- 판정의 상태는 `DONE`·`RUN`·`WAITING`·`WAIVED`·`BLOCKED`이고 까닭은 `SUBMIT_DEADLINE_PASSED`, `REJECTED_FILE`, `STUCK_LOADING_FILE`, `SUBMIT_PENDING`, `EARLIER_DAY_SUBMIT_PENDING`, `PAYOUTS_PENDING`이다.
- `last_detail`은 끝나지 않은 단계를 `결제사:단계=상태(까닭)!실패코드`(소유 상실은 `!RUN_LOST`)로 적고(같은 결제사 안은 `,`), 결제사 사이와 `unmet=`, `excluded=`, `prepared=`, `failed=`는 `;`로 잇는다. 1000자를 넘으면 뒤를 버린다. `DONE`이 되면 비우고 `EXPIRED`에는 남긴다. 횟수를 올리지 않는 바쁨은 적지 않는다.
- 바쁨으로 멈췄고 횟수를 올리지 않으면 `next_attempt_at`을 지금으로 두고, 올리면 재시도 간격 뒤로 둔다. ⑥ 뒤에 남은 회차의 첫 재시도 간격은 `retry-min`이다.
- 비동기 실행기는 종료 때 돌던 작업을 기다리지 않는다.
- `start-date`가 없으면(스케줄이 꺼진 경우만 가능) `runOnce`는 영업일 행을 열지 않는다.
- `start-date`를 뒤로 옮기면 그 이전의 `OPEN` 행은 다음 주기에 `EXPIRED`가 된다.

#### 고친 4a~4c 테스트

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `AcquisitionSubmitterTest.finalStateIsNeitherOverwrittenNorCounted` | 호출부 | `submitOne`의 반환형이 바뀌었다 |
| `HttpSettlementGatewayTest.non200AndTimeoutAndOversizedBodyAreUnknown` | 통신 실패의 기대에 `noResponse = true` | 무응답을 가리는 필드 추가 |
| `SettlementPropertiesTest.defaultsMatchDesign` | `async-threads` 기본값 단언 추가 | 새 설정 |
| `ImportSourceFileJobTest`(클래스 설정) | `settlement.import.chunk-size=1` | 재검증 시나리오. 기대값은 바꾸지 않았다 |
| `OpsSettlementApiTest.settlementApiRequiresOpsToken` | 새 경로의 인증 확인 | 경로 추가 |
| `CloseSettlementJobTest`, `SourceFileImporterTest`(클래스 설정) | `SourceFileParser` 스파이 빈 추가 | 재검증 시나리오. 기대값은 바꾸지 않았다 |
| `OpsSettlementApiTest`(클래스 설정) | `SourceFileParser`·`ImportSourceFileJob` 스파이 빈, `@AfterEach`의 비동기 실행 대기 추가 | 재검증·비동기 시나리오. 기대값은 바꾸지 않았다 |
| `SettlementJobRunnerTest`(클래스 설정) | `@AfterEach`에 비동기 실행 대기 추가 | 테스트 격리 |
| `IntegrationTest`, `TestTime` | 새 테이블 정리와 주기 상태 초기화, `clock()` 추가 | 테스트 격리와 도우미 |

#### 알려진 한계(4d에서 고치지 않음)

- 스케줄의 지표와 알림이 없다. 막힘과 `EXPIRED`는 조회 API와 WARN 로그로만 안다. `EXPIRED` 영업일을 스케줄로 되돌리거나 다음 시도를 앞당기는 명령도 없다. (지표와 알림은 Phase 5b에서 해소. 되돌리거나 앞당기는 명령은 여전히 없다.)
- 업로드와 재검증은 동기로만 돈다. 비동기 실행은 취소할 수 없고, 앱이 내려가면 이어지지 않는다(`RUNNING`으로 남아 `leaseExpired`로 보이다가 다음 작업이 시작할 때 `ABANDONED`).
- 달력이 없어 주말·공휴일에도 영업일마다 체인이 돈다.
- 결제사 하나가 내려가 있으면 그 영업일의 시도마다 대사가 한 번씩 돈다(실패한 실행도 선행 조건에 걸린다). 실패가 이어지면 재시도 간격이 두 배씩 늘고, 간격은 `retry-max`를 넘지 않는다. (Phase 5c에서 대사 1회의 비용이 줄었다. 10만 건 정상 입력의 ⑤ 중앙값 13.63초. 반복하는 구조는 그대로다.)
- 수동 종결과 조정은 그 영업일의 다음 시도까지 기다린다. `retry-max`는 다음 시도 시각을 정하는 간격의 상한이지 반영까지의 상한이 아니다. 주기 간격, 앞선 영업일의 처리, 미완료 회차, 배타로 더 늦어질 수 있고, `DONE` 뒤의 조정은 다음 영업일의 마감까지 기다린다.
- `start-delay` 전제("주기와 lease". 커밋 시간과 인스턴스 사이의 시계 차이)가 깨져도 ①이 놓친 그 원장은 빠지지 않는다. 그 영업일이 아직 `OPEN`이고 ①의 기한(`submit-wait`) 안이면 ①이 다시 실행할 단계가 되어 다음 시도가 청구하고, 아니면 뒤 영업일의 ①이 청구한다. 그사이 영업일이 닫혔으면 `ACQUISITION_LATE`로 드러나고 든 그룹은 제외된다. 앞의 경우는 `DailyChainWorkerTest.ledgerCommittedAfterTheSubmitIsStillClaimedAndShowsUpLate`가 확인한다. 영업일이 `DONE`이 된 뒤에 커밋되는 경우의 테스트는 없다.
- `DONE`이 된 영업일은 다시 보지 않는다. 그 뒤의 새 후보는 ⑥을 직접 실행해야 하고, 대기 중인 조정은 다음 영업일의 마감까지 기다릴 수 있다.
- ①이 넘어간 영업일의 미확정 청구는 뒤 영업일의 ①이 보낼 때까지 다시 보내지 않는다.
- 하루 넘게 밀린 청구는 스케줄이 끝까지 가져가지 못한다(`ACQUISITION_LATE`의 수동 종결이 필요하다).
- 막힘은 내려받은 거부 파일의 행을 본다. 결제사가 같은 영업일의 파일을 다른 바이트로 고쳐 내놓아도(닫히기 전에 받은 `PARTIAL` 매입 결과의 거부 포함) 스케줄은 다시 받지 않는다. 재검증하거나 `IMPORT_*`를 직접 실행하면 풀린다.
- V12 이전에 적재한 파일은 `downloaded_at`이 없다. `start-date` 이후 영업일에 그런 지급 예정 파일이 있으면 스케줄이 ③을 한 번 더 실행한다.
- 닫힘의 근거는 앱이 내려받은 기록뿐이다. 앱 밖에서 결제사의 영업일을 닫은 것은 알지 못한다.
- 응답하지 않는 청구가 `halt-after-unresponsive`건 이상 남으면 ①은 매번 `FAILED`로 끝난다(다른 청구는 그 전에 보내진다). 성공한 ①이 생기지 않아 그 결제사의 ③이 날마다 기한(`submit-wait`)까지 밀린다. 그 건수보다 값을 크게 올려 다시 띄우면 풀린다.
- 재검증으로 `REJECTED`가 된 중단 파일이 적재 도중에 만든 `SOURCE_CONFLICT` 이슈는 남는다. 그 이슈가 가리키는 그룹은 운영자가 수동 종결할 때까지 마감에서 제외된다.
- 중단 처리된(`ABANDONED`) 실행의 본문이 자기 이유(내려받기 미수신, 파일 거부 등)로 실패하면 응답은 409 `SETTLEMENT_RUN_LOST`가 아니라 그 실패의 코드다. 실행 기록에는 실패 코드가 없다.
- 설정 검증은 `submit-wait ≤ lookback-days × 24시간`으로 보고, 만료는 영업 시간대의 달력 날짜로 본다. 일광절약시간이 시작하는 날(23시간)이 끼면 `lookback-days = 1`, `submit-wait = 24h` 같은 최소 설정에서 영업일이 청구 기한보다 최대 1시간 먼저 `EXPIRED`가 되고, `start-delay`가 `lookback-days`일에 아주 가까우면 그날의 행이 열리지 않을 수 있다. 기본 시간대 `Asia/Seoul`에는 일광절약시간이 없어 영향이 없다. 일광절약시간이 있는 시간대를 쓰려면 `submit-wait`와 `start-delay`를 `lookback-days`일보다 1시간 넘게 짧게 둔다. 만료 범위를 실제 청구 기한으로 계산하도록 고치는 것은 하지 않았다.
- 재검증의 감사 로그는 실행이 끝난 뒤에 써서 빠지는 경우가 있다. 다시 연 파일이 적재 도중 실패하면 `REJECTED` → `LOADING`이, `LOADED` 커밋 뒤 종료 트랜잭션이 실패하면 그 전이가 남지 않는다. 다시 연 파일을 뒤의 적재가 선완료로 끝내면 `REJECTED` → `LOADED` 전체가 감사 로그에 없고 실행 기록의 `importFileId`로만 추적한다. 프로세스가 적재 도중 죽는 경우도 남길 수 없다. 거부가 커밋된 뒤 실행 소유를 잃은 경우에는 남는다.
- 비동기 실행 행이 `SUCCEEDED`가 된 직후 여유를 놓기 전의 틈에는 새 `async` 요청이 503을 받을 수 있다. 실행 행이 없으므로 다시 내면 된다.
- 판정의 원장 확인(그날의 확정 여부, 앞선 날 확인)은 `payment_entry`를 생성 시각 구간으로 읽는데 `created_at`이 앞서는 인덱스가 없다. 원장이 커지면 주기의 판정이 느려질 수 있다. (Phase 5c에서 측정: 원장 100만 행에서 0.5초. 인덱스는 더하지 않았다.)
- 처음 받는 바이트가 다른 중단 파일의 선완료에 막히면 파일 행이 생기지 않아 `downloaded_at`도 남지 않는다. 그 단계는 `STUCK_LOADING_FILE`로 막히고 지급 예정이면 닫히지 않은 것으로 남는다(③을 다시 허용하지 않는 보수적인 쪽).
- 여러 인스턴스의 실제 lease 만료와 프로세스 종료는 검증하지 않았다. 같은 프로세스 안의 두 주기로만 확인했다.
- 주기는 한 스레드로 단계를 차례로 실행한다. 결제사별 병렬 실행은 하지 않는다.
- 스케줄이 켜져 있고 그 영업일 행이 `OPEN`이면 회차를 포기해도 다음 시도에서 새 회차로 다시 마감한다(`DailyChainWorkerTest.preparedRunWithAllItemsCommittedDoesNotFinishTheDay`). 그 영업일의 마감을 막으려면 포기하기 전에 스케줄을 끈다. `CLOSED` 회차는 되돌릴 수 없다.
- `start-date` 이전의 미마감 영업일은 사람이 처리한다. 다만 `start-date`의 ①은 그 영업일까지의 청구 없는 카드 원장 전부로 청구를 만든다(4a의 "도입 절차" 한계 그대로).
- 4c의 이월(지급 보류의 해제, 음수 지급의 상계, 입금 반환, 다중 가맹점·통화·계좌, 부분 취소, 최종본이 빠뜨린 행, 조정을 대사에 반영)은 그대로다. (부분 취소는 Phase 6b에서 구현했다.)

#### 이월

- 지표·알림과 10만 건 배치 측정 → Phase 5. (지표·알림은 Phase 5b에서 해소. 10만 건 측정은 5c로 이월.) (Phase 5c에서 10만 건을 측정했다.)
- 잘못 실패 처리된 승인의 환불, 이상 예약 해제, 보상 취소의 운영 조치 API → 그 뒤의 별도 단계(사용자 결정).

#### 전체 확인

`./gradlew --offline :mock-gateway:test --rerun :test --rerun`(2026-12-25): 앱 1495건, mock-gateway 152건, 실패 0, 오류 0. 최종 리뷰와 구현의 Codex 리뷰 1~3회차를 반영한 뒤에는 `./gradlew --offline :test`(2026-12-26)로 앱 1524건, 실패 0, 오류 0을 확인했다(mock-gateway는 바꾸지 않았다).

#### 설계·계획 리뷰

- 설계서는 Codex 리뷰 3회에서 모두 FAIL이었고 기각은 없다. 3회차 지적 4건의 수정은 다시 검증하지 않았다.
- 구현의 Codex 리뷰 1회차: FAIL(높음 1·중간 3·낮음 2), 기각 0건. 높음 1건은 코드를 바꾸지 않고 전제를 문서에 적었다.
- 구현의 Codex 리뷰 2회차: FAIL(중간 3·낮음 2). 1회차의 높음(늦게 커밋된 원장)은 문서 처리를 조건부로 수용. 중간 둘(조정만 있는 날의 마감 실패, 다른 스케줄 주기가 준비한 회차의 귀속)은 고쳤고, 중간 하나(소유를 잃은 실행이 자기 이유로 실패했을 때의 응답)는 문서만 고치고 코드 변경은 기각했다(이유: 4a부터의 동작이고 설계 5.8이 정한 것은 `RunLostException`의 대응이다. 응답이 사실과 다르지 않다(그 실패는 실제로 났다). 예외를 바꾸면 재검증에서 거부가 커밋된 뒤 소유를 잃은 경우의 감사 로그가 빠지거나 원인을 `ops`까지 나르는 구조가 더 필요하다).
- 구현의 Codex 리뷰 3회차(마지막): FAIL(중간 2·낮음 1). 2회차의 중간 둘은 해결, 기각한 하나는 수용됐다. 새 중간 둘 가운데 하나(완료 쓰기의 조건)는 고쳤고, 하나(일광절약시간 시간대의 만료 경계)는 알려진 한계로 적었다. 낮음 하나(기각 근거의 문장)는 고쳤다. 리뷰 상한(3회)이라 이 수정은 다시 검증하지 않았다.
- 구현 계획서는 Codex 리뷰 3회에서 모두 FAIL이었다(1회차 높음 4·중간 9·낮음 2, 2회차 높음 1·중간 6·낮음 3, 3회차 중간 3·낮음 2). 기각은 없다. 3회차 지적 5건의 수정은 다시 검증하지 않았다.

### Phase 5a 소유권 결정 (2026-12-26)

설계: `docs/superpowers/specs/2026-12-26-phase5a-ownership-design.md`. 계획: `docs/superpowers/plans/2026-12-26-phase5a-ownership.md`. 새 의존성은 없고 Mock은 바꾸지 않았다. PDF p.6의 "서버가 주문 원천의 금액과 소유자를 검증한다"·조회의 "권한 확인"과 p.17의 "고객별 거래 소유권 검사"를 채운다. 그 전에는 `paymentId`만 알면 남의 결제를 조회·취소할 수 있었고, `orderRef`만 알면 남의 주문을 결제해 주인의 포인트를 쓸 수 있었다.

#### Phase 5를 나눈 것 (사용자 결정, 2026-12-26)

5a 호출자 신원·소유권 검사, 5b 지표, 5c 배치 10만 건 측정과 개선, 5d 결제 부하와 복구 시간 측정, 5e 테스트 리포트·ADR·시연 README. 5a가 먼저인 이유는 API 계약이 바뀌어 뒤의 부하 스크립트와 시연 문서가 여기에 기대기 때문이다.

#### 사용자 결정 (2026-12-26)

| 정한 것 | 선택 | 배제한 것과 이유 |
|---|---|---|
| POS 결제의 호출자 | 매장 단말. 회원은 자기 ONLINE 거래만, 단말은 POS 거래 전부를 다룬다 | 회원 본인: 회원 ID만 비교해 단순하지만 매장 직원의 취소를 표현할 수 없다 |
| 신원을 받는 방식 | 앞단이 확인한 신원을 헤더(`X-Member-Id`·`X-Terminal-Id`)로 받고, 앞단인지는 채널별 비밀값(`X-Client-Token`)으로 확인한다. 운영 API와 같은 방식이고 새 의존성이 없다. 비용은 ONLINE 비밀값이 새면 모든 회원을 사칭할 수 있다는 것이다 | 서명된 토큰(JWT): 회원 ID를 위조할 수 없지만 Spring Security·키 관리·모의 발급 서버가 필요해 소유권보다 인증에 드는 일이 커진다. "남의 거래를 다룰 수 없다"의 판정은 두 안에서 같고, 판정 코드는 `Caller`만 보므로 뒤에 바꿀 때 인터셉터만 바뀐다 |

#### 검사 순서

- 결제 생성: 신원(401) → 본문·`Idempotency-Key` 형식(400) → 호출자가 다루는 채널인지(주문을 조회하지 않는다) → 주문 ID·회원 ID를 잠금 없이 읽어 소유권 확인 → **그 주문 ID로** 행 잠금 → 멱등 재생·금액 검증·활성 결제 검사·라우팅·저장.
- 취소: 결제의 채널·회원 ID를 잠금 없이 읽어 소유권 확인 → 멱등 재생 → 잠금·상태 판정·저장. 멱등 충돌 뒤의 재조회도 소유권을 다시 거친다.
- 조회: 결제와 Leg를 JOIN 하나로 읽은 뒤 소유권을 확인한다.

소유권을 잠금보다 먼저 보는 까닭은, 잠근 뒤에 검사하면 주인의 결제가 주문을 잠근 동안 남의 요청도 기다려 대기 시간 초과가 없는 주문과 구분되고, 남의 요청이 주인의 주문을 잠그게 되기 때문이다. `orderRef`가 아니라 검사한 주문 ID로 잠그는 까닭은, 그사이 주문이 지워지고 같은 참조로 다른 회원의 주문이 들어오면 검사하지 않은 주문을 결제하기 때문이다. 회원과 채널은 바뀌지 않아 잠근 뒤에 다시 검사하지 않는다. 잠금 전에 엔티티를 읽지 않는다는 기존 규칙은 그대로다. 멱등 재생·금액 검증(422)·활성 결제 검사(409)·상태 판정(409)보다 앞이라, 남의 결제 결과, 주문 금액, 결제의 유무와 상태가 새지 않는다.

#### 404로 통일한 이유

남의 거래는 없는 거래와 같은 404다. 403은 대상이 있다는 것을 알려 주므로 쓰지 않는다. 상태 코드, `code`, `title`, `detail`이 같다. 운영자가 구분할 수 있도록 대상이 있는데 거부한 경우(와 채널이 달라 거부한 경우)에만 WARN을 남긴다.

#### V13

`idempotency_request.client_scope`가 `ONLINE`인 행(결제 생성·취소)을 결제의 회원으로 `ONLINE:{memberId}`로 옮긴다. 옮기기는 범위를 나누기만 하므로 `(client_scope, operation, idem_key)`는 계속 유일하고, `payment_id`의 FK(V6) 때문에 짝이 없는 행은 없다. 옮기지 않으면 배포 전에 받은 키의 재요청이 새 요청이 된다. 같은 이유로 **V13을 적용하기 전에 옛 버전 앱을 모두 내린다**(README "배포 순서"의 안내).

#### 고친 기존 테스트

기대값(상태 코드, 오류 코드, 상태, 금액, 건수)은 바꾸지 않았다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| 결제 API를 HTTP·MockMvc로 부르는 테스트(`CancelAcceptanceTest`, `PaymentApiTest` 등) | 신원 헤더 추가와 줄바꿈 | 신원이 없으면 401 |
| `PayCommand`·`CancelCommand`를 직접 만드는 테스트(acceptance, ops, payment, recovery, settlement, gateway) | 호출자 인자(`TestCallers`) 추가와 줄바꿈 | 두 명령이 `Caller`를 필수로 가진다 |
| `CancelServiceIntegrationTest` | 훅 이름 `afterChannelRead` → `afterOwnerRead`, 주석 | TX1이 잠금 전에 읽는 것이 채널에서 소유자로 바뀌었다 |
| `SchemaConstraintTest` | 잠금 조회를 `findForUpdateById`로, 대소문자 확인 도우미 `lockedOrderRef` → `storedOrderRef`(잠그지 않는 `findOwner` + `findById`), 주석 | `(channel, orderRef)` 잠금 조회를 지웠다 |
| `PaymentServiceIntegrationTest` | 직접 넣는 멱등 행의 범위 `'ONLINE'` → `'ONLINE:1'` | 범위가 회원별이다 |
| `CancelCircuitTest` | 회로가 열렸을 때의 재조회 2건 추가 | 다른 회원의 같은 키 행이 함께 있는 경우 |
| `IntegrationTest`, `TestOrders`, `RecoveryScenarios` | 테스트 비밀값, 회원을 받는 주문 생성, 호출자 | 공용 도우미 |

#### 설계서에 없던 것을 구현하며 정한 것

- `Caller`는 `payment.application`의 sealed interface이고 `Member`·`Terminal` 두 record다. `handles`(대상을 조회하기 전의 채널 판정), `owns`, `idempotencyScope`, `logLabel`을 답한다.
- 인터셉터가 `Caller`를 요청 속성에 담고 컨트롤러가 필수 `@RequestAttribute`로 받는다.
- 오류 본문은 `PaymentProblems`로 빼서 컨트롤러 예외 처리기와 인터셉터가 함께 쓴다. 운영 API 인터셉터의 코드는 함께 쓰지 않았다.
- 소유권 확인과 주문 잠금 사이를 재현하는 훅 `PayHooks.afterOwnershipCheck`를 두었다. `(channel, orderRef)`로 잠그던 `findForUpdate`는 지우고 `findOwner`·`findForUpdateById`로 나눴다.
- 조회는 검사하는 `viewOwnedBy`(공개)와 검사하지 않는 `view`(패키지 전용, 서비스의 응답용)로 나눴다.
- 로그 형식은 `소유권 거부: operation=PAY|GET|CANCEL, caller=MEMBER:{id}|TERMINAL:{id}, targetId=`와 `POS 요청: operation=PAY|CANCEL, paymentId=, terminalId=, started=`다. `started`는 이 요청이 결제나 취소를 새로 시작했는지다(포인트 단독은 true, 재생과 이미 진행·완료된 취소는 false).
- 인터셉터가 자기를 거친 결제 API의 모든 응답(401·404 포함, 인터셉터 전에 끝나는 405는 제외)에 `Cache-Control: no-store`를 넣는다. 신원을 자체 헤더로 받아 공유 캐시가 호출자를 구분하지 못하므로, 한 호출자의 응답이 다른 호출자에게 나가지 않게 한다.
- 컨트롤러는 `HttpHeaders` 대신 `HttpServletRequest`에서 `Idempotency-Key`만 읽는다. Spring MVC의 TRACE 로그가 핸들러 인자를 문자열로 남겨 `HttpHeaders`로 받으면 `X-Client-Token` 값이 로그에 남는다.

#### 알려진 한계(5a에서 고치지 않음)

- ONLINE 비밀값이 새면 모든 회원을 사칭할 수 있다. 실제 서비스라면 서명된 토큰이나 상호 TLS가 필요하다. 앱은 앞단이 보낸 회원·단말 ID가 맞는지 확인하지 못하고, 앞단은 이 프로젝트에 없다.
- 비밀값의 무중단 교체를 지원하지 않는다(채널마다 값이 하나다).
- POS 단말은 다른 매장의 거래도 다룰 수 있고, POS에서 회원 포인트를 쓸 때 회원 동의를 확인하지 않는다.
- 누가 POS 취소를 했는지는 로그에만 있다. 로그에 취소 시도 ID와 결과가 없어, 거절된 뒤 다시 취소한 결제는 `started=true`가 여러 줄 남고 어느 줄이 성공한 취소인지는 시각을 `payment_attempt`와 맞춰 봐야 안다. TX1 커밋과 로그 사이에 프로세스가 죽으면 남지 않는다.
- `member_id`가 0 이하인 주문은 회원이 다룰 수 없다.
- 요청 횟수 제한과, 응답 시간 차이로 거래의 존재를 추측하는 것의 방어는 없다.
- 결제 API의 계약이 바뀌었다. 신원 헤더가 없는 기존 호출은 모두 401이며 옛 방식을 함께 받는 기간은 두지 않는다.
- 취소 재조회(`findExisting`)의 소유권 검사는 검사를 통과한 TX1 뒤에만 지나는 이중 방어라, 이것을 빼도 실패하는 테스트가 없다.
- 테스트 JVM 힙이 기본값(512MB)이면 전체 실행이 11분대이고 Full GC가 반복됐다. 2GB로는 약 6분이며, 저장소 설정은 바꾸지 않았다.
- 5a와 무관한 간헐 실패: 5a 이전 커밋에서 `OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`가 데드락으로 한 번 실패한 것을 관찰했다. 재현과 원인 조사는 하지 않았다.

#### 이월

- 운영 API의 역할 기반 권한(PDF p.17). 지금의 공용 토큰 그대로다.
- 로그인, 회원 관리, 단말 등록, 토큰 발급.

#### 전체 확인

`./gradlew --offline --init-script <힙 2GB 초기화 스크립트> :mock-gateway:test --rerun :test --rerun`(2026-12-26): 앱 1574건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0. README의 "로컬 실행"과 결제 API 명령은 별도 compose 프로젝트의 빈 볼륨에서 실제로 실행해 확인했다. 실제 Tomcat에서 헤더 없이 보낸 경로 변형(퍼센트 인코딩, `;` 파라미터, 이중 슬래시, `..`, 대문자, HEAD)은 401·404·400이었고 결제 내용을 돌려주지 않았다.

#### 설계·계획 리뷰

- 설계서 Codex 리뷰: 1회차 FAIL(중간 3·낮음 2: 주문 잠금 뒤의 소유권 검사, POS 단말 ID의 신뢰 경계, 취소 멱등성 격리의 완료 조건, 검증 순서 서술, 생성 404 본문 비교), 2회차 FAIL(중간 1·낮음 1: 검사한 주문과 잠근 주문이 같다는 보장, 회로 재조회 시나리오 분리), 3회차 PASS(2회차 수정 부분만). 기각은 없다. 이와 별도로 구현자 관점 점검에서 2건(운영자의 결제 상태 확인, POS 로그의 시점과 구분)을 반영했다.
- 구현 계획서 Codex 리뷰: 1회차 FAIL(중간 4·낮음 2), 2회차 FAIL(중간 1·낮음 1), 3회차 PASS(2회차 수정 부분만). 기각은 없다.
- 구현의 전체 브랜치 검토: 병합을 막는 지적 없음(낮음 2건, 테스트 단언 보강으로 반영).
- 구현의 Codex 리뷰: 1회차 FAIL(중간 2: 응답의 `no-store` 누락, MVC TRACE 로그의 비밀값. 낮음 1). 중간 둘은 고쳤고 낮음 하나(주문을 잠근 뒤 회원·채널 재검증)는 기각했다(이유: 한 행의 회원과 채널은 바뀌지 않는다는 것이 설계의 전제이고 바꾸는 코드가 없다. 주문 원천이 회원을 바꾸는 기능이 생기면 재검증을 더해야 한다). 2회차 PASS, 기각도 수용됐다.
- 문서의 Codex 리뷰: 1회차 FAIL(중간 1: 거부 로그로 거래의 존재를 구분하는 설명, 낮음 2: POS 취소 로그의 추적 한계, `no-store`의 적용 범위). 모두 고쳤고 2회차 PASS.

### Phase 5b 지표 결정 (2026-12-26)

설계: `docs/superpowers/specs/2026-12-26-phase5b-metrics-design.md`. 계획: `docs/superpowers/plans/2026-12-26-phase5b-metrics.md`. PDF p.17의 모니터링 항목과 앞 단계가 Phase 5로 미룬 지표를 채운다(대응은 설계 5.9, 지표 목록은 README "지표와 알림 (Phase 5b)"). 새 실행 의존성은 `micrometer-registry-prometheus` 하나이고 Mock은 바꾸지 않았다.

#### 사용자 결정

| 정한 것 | 선택 | 배제한 것과 이유 |
|---|---|---|
| 범위 | 지표 + 로컬 대시보드 + 알림 규칙(외부 발송 제외) | 지표만: 추이를 볼 화면이 없다. 지표 + 대시보드: 미뤄 둔 "알림"이 남는다 |
| 값을 얻는 곳 | 사건(비율·지연)은 코드에서, 상태(적체)는 앱의 주기적 SQL로 | 전부 주기적 SQL: 응답시간 분포를 구할 수 없고 거래가 쌓일수록 무거워진다. 상태 SQL을 외부 exporter로: 테이블·상태 이름이 앱 밖에 복제되고 컨테이너와 DB 계정이 는다. 앱 메모리에서 적체를 더하고 빼기: 재시작과 여러 인스턴스에서 틀려 후보에 넣지 않았다 |

#### 세는 규칙

- 결제 시도 하나는 `INITIAL`(결제사의 첫 응답 반영)을 최대 한 번, `RECOVERY`(복구 조회로 확정)를 최대 한 번 센다. 다른 경로가 이미 처리해 버려진 응답과 멱등 재생은 세지 않는다. `RECOVERY`는 확정됐을 때만 세고 재예약은 세지 않는다.
- 트랜잭션의 `afterCommit`에서 센다. 롤백되면 세지 않는다. 기록 중의 예외는 기록하는 쪽에서 잡아 결제·취소·복구의 결과를 바꾸지 않는다.
- 최초 승인율·거절율·미확정율은 `INITIAL`의 각 결과 ÷ `INITIAL` 전체, 최종 승인율은 `APPROVED`(두 phase) ÷ `UNKNOWN`을 뺀 전체, 장애 비율은 `INITIAL`의 (`UNKNOWN` + `NOT_SENT`) ÷ `INITIAL` 전체다. 거절은 장애가 아니다.
- `payment.attempt.results`의 태그 조합은 기동할 때 0으로 만든다. 처음 생긴 장애가 한 수집 간격에 몰리면 `increase`가 그 증가를 보지 못하기 때문이다. 회로 전이와 선점 실패 누계도 같다. `payment.recovery.duration`(결제사 × operation)과 `payment.attempt.call`(결제사 × 채널 × `AUTHORIZE`·`CANCEL`) 타이머도 같은 이유로 0건으로 만들어 둔다. 첫 수집보다 먼저 끝난 사건은 이렇게 해도 보이지 않는다(알려진 한계).
- `payment.gateway.calls`는 실제로 나간 HTTP 호출만 잰다(계측 래퍼를 회로 래퍼 안쪽에 둔다). 회로가 열려 부르지 않은 요청이 0ms로 섞이면 지연이 좋아 보인다.
- 태그에는 앱이 정한 상수만 넣는다. 결제 ID, 주문 참조, 회원·단말·운영자 ID, 외부 거래 ID, 토큰, 결제사의 `declineCode`는 넣지 않는다.
- 같은 DB나 서버를 본 값(SQL 집계, `mysql.row.lock.*`)은 인스턴스 사이에서 `max`, 각자 센 사건은 `sum`, 인스턴스마다 다른 상태(연속 선점 실패, 회로, Bulkhead, 커넥션 풀, 집계 성공 시각, 최근 대사 상태)는 `instance`별로 본다.
- 건수의 기준은 DB 원장이다. 지표는 추이용이다.

#### 타임아웃 구분, 노출, V14

- 원인 체인에 연결 타임아웃이 아닌 `HttpTimeoutException`이 있으면 사유를 `RESPONSE_TIMEOUT`으로 한다. 판정(`Unknown`, `Failed`)과 회로 집계는 바꾸지 않았다.
- 관리 포트는 `127.0.0.1:8081`이고 `health,info,prometheus`를 연다. 지표에는 인증이 없고 같은 호스트에서만 닿는 것이 경계다. 로컬 Grafana는 익명 보기 권한만 열고 로그인 폼과 Basic 인증을 끈다(기본 관리자 계정으로 관리 API를 쓰지 못하게).
- V14는 `reconciliation_issue.opened_at`을 더한다. `first_seen_at`은 기한 전 대기로 처음 본 시각일 수 있어 처리시간의 기준이 될 수 없다. 처리시간은 `resolved_at - opened_at`이고 다시 열린 이슈는 마지막으로 열린 때부터 잰다. 기존 행은 비워 두고 평균에서 뺀다(지어낸 시각을 넣으면 처리시간이 실제보다 짧아진다). **V14를 적용하기 전에 옛 버전 앱을 모두 내린다**(README "배포 순서").

#### 알림

알림 15개(규칙은 16개. `MetricsSnapshotStale`이 "성공하다 멈춤"과 "한 번도 성공 못 함" 두 규칙이다)를 `monitoring/prometheus/rules/payment-lab.rules.yml`에 두고 `promtool`의 규칙 테스트로 검증한다. 임계값과 지속 시간은 **실측 전의 가정**이며 Phase 5d에서 실측한 뒤 고친다. Alertmanager와 외부 발송은 두지 않았다. (Phase 5d: 결제·복구 알림 여섯 개를 실측과 대조했고 수치는 바꾸지 않았다. 켜지는 쪽까지 본 것은 둘이다. 나머지 알림은 실측하지 않았다. "Phase 5d 부하·복구 결정")

#### 설계서에 없던 것을 구현하며 정한 것

- 상태 지표를 그리는 대시보드의 값 패널은 앱이 내려가 있으면 0이나 옛 값이 아니라 값 없음으로 보이게 했다. 복구·정산·포인트의 상태 지표는 그 집계가 성공한 적이 없을 때도 값이 없다. 행 잠금 지표(`mysql.row.lock.*`)는 예외로 첫 집계 전에도 0이라, "행 잠금 대기" 패널은 0을 그린다. 값 하나를 보이는 패널은 instant 질의를 쓰고, 정산 이슈 수·금액 패널은 0을 정산 집계가 성공한 적이 있을 때만 그린다.
- 실제 화면을 띄워 확인하며 고친 것: 평균 처리시간의 빈 값 문구를 "데이터 없음"으로(원인을 단정하지 않는다), 켜진 알림 수·마지막 대사 성공을 instant로, 최근 대사 상태가 빈 칸이던 것을 "데이터 없음"으로, 최근 대사 상태는 상태 이름을 크게 보이고 `FAILED`는 빨강·`SUCCEEDED`는 초록·나머지는 중립 색으로, 시각·상태 패널의 기본 임계값 색(빨강·초록)을 없앰, 값 없음이 초록(정상)으로 보이던 패널의 기본 색을 회색으로, 회로 상태의 줄 이름 순서를 바꿔 결제사가 잘리지 않게 함.

#### 고친 기존 테스트

설계 5.4가 정한 사유 코드 변경 말고는 기대값을 바꾸지 않았다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `HttpPaymentGatewayTest`의 `plainHttpTimeoutIsUnknown`, `httpTimeoutWithConnectCauseIsUnknown`, `readTimeoutIsUnknown`, `cancelTimeoutIsUnknown` | 기대 사유 `COMMUNICATION_ERROR` → `RESPONSE_TIMEOUT` | 응답 타임아웃을 구분한다(5.4) |
| `HttpSettlementGatewayTest`의 `non200AndTimeoutAndOversizedBodyAreUnknown`, `connectionFailureIsUnknownWithNoResponseButUnparsableBodyIsNot`(응답 없는 서버) | `Unknown("COMMUNICATION_ERROR", true)` → `Unknown("RESPONSE_TIMEOUT", true)` | 위와 같음 |
| `GatewayConfigTest` | 컨텍스트에 `SimpleMeterRegistry` 빈 추가 | 게이트웨이 설정이 지표 저장소를 받는다 |
| `RecoveryWorkerRegistrationTest`, `RecoveryParkingTest` | 생성자 인자 추가 | `RecoveryWorker`가 `ClaimMetrics`를 받는다 |
| `IntegrationTest` | `payment.metrics.snapshot.enabled=false` | 테스트는 집계를 직접 부른다 |

#### 알려진 한계(5b에서 고치지 않음)

- 커밋과 `afterCommit` 사이에 프로세스가 죽으면 그 건은 카운터에 없다. 카운터는 재시작하면 0부터다.
- 기동 뒤 첫 수집(최대 15초)보다 먼저 끝난 사건은 `increase`·`rate`에 잡히지 않는다. 0인 표본이 저장된 적이 없기 때문이다. 누계에는 들어 있다.
- `increase`는 관측한 증가를 구간 전체로 늘려 어림한 값이다. 그래서 `AuthorizationFailureRatioHigh`는 실제 시도가 19건이어도 20건으로 보고 켜질 수 있다. 규칙 테스트의 19건 사례는 카운터가 0에서 시작하는 경우만 본다.
- `payment.gateway.calls`는 사유별로 미리 만들어 두지 않아, 어떤 사유가 처음 생긴 순간의 증가는 패널에 보이지 않는다(알림은 미리 만들어 둔 `payment.attempt.results`를 쓰므로 영향이 없다).
- DB 락 지표(`mysql.row.lock.waits`, `mysql.row.lock.time`, `mysql.row.lock.current.waits`)는 첫 집계가 성공하기 전까지 0이라 "대기 없음"과 구분되지 않는다. 누적 카운터 둘은 첫 집계가 실패한 채 수집되면 뒤에 그래프가 한 번 튈 수 있다(알림에는 쓰지 않는다).
- 행 잠금 대기는 MySQL 서버 전체의 값이다. 어느 쿼리나 테이블인지 알 수 없고, 로컬에서는 Mock의 대기가 섞인다.
- 앱이 꺼져 있으면 상태 지표와 그 알림도 없다(`AppDown`이 알린다). Prometheus가 꺼져 있으면 아무것도 알리지 않는다. 외부로 발송하지 않으므로 화면을 보지 않으면 알 수 없다.
- 정산 이슈 지표는 대사가 커밋한 판정의 집계다. 대사가 밀리거나 도중에 실패하면 실제보다 늦다.
- 선점을 막는 행의 식별은 하지 않는다. ID는 태그에 넣지 않으며 README의 적체 SQL로 첫 행을 찾는다.
- 응답 본문을 받는 중의 타임아웃은 다른 통신 오류와 구분되지 않는다.
- V14 전에 열린 이슈는 다시 열리기 전까지 평균 처리시간에 들어가지 않는다.
- 지표 경로에 인증이 없다. 로컬 바인딩이 유일한 경계다. 리눅스 Docker Engine에서의 수집 설정은 확인하지 않았다.
- 미해소 이슈와 포인트 계정의 합계는 행 수에 비례해 읽는다. 10만 건에서의 비용은 5c에서 잰다. (Phase 5c에서 측정: 미해소 이슈 약 10만 건 집계 0.14초, 포인트 계정 약 10만 개 합계 0.12초.)
- 대시보드 표시: 회로 상태 패널의 줄 이름 첫 글자와 "밀린 작업 수와 지연"의 범례 일부가 1800px 폭에서도 잘린다. 이슈가 없을 때 유형별 이슈 수·차이 금액의 0 선은 범례 이름이 비어 있다.

#### 이월

- 선점 실패 행의 식별, 알림의 외부 발송, 10만 건 배치 측정(5c), 결제 부하와 복구 시간 측정 및 알림 수치 조정(5d). (Phase 5c에서 10만 건 배치 측정은 마쳤다. Phase 5d에서 결제 부하와 복구 시간 측정, 알림 대조를 마쳤고 수치는 바꾸지 않았다. 선점 실패 행의 식별과 알림의 외부 발송은 남는다.)

#### 실제 실행 확인 (2026-12-26)

별도 compose 프로젝트의 빈 볼륨(개발용 볼륨은 쓰지 않음)에서 `monitoring` 프로파일과 앱을 띄웠다(macOS, Docker Desktop). 수집 대상 `up`, 8080의 `/actuator/prometheus` 404, 승인·거절·응답 타임아웃을 섞은 18건 뒤 결제·결제사 패널에 값이 보이고 타임아웃이 `RESPONSE_TIMEOUT`으로 보였다. 타임아웃 3건은 복구가 승인으로 확정했고 원장 건수(성공 14, 거절 4)가 일치했다. 규칙 16개가 오류 없이 올라왔고, 앱을 내리면 `AppDown`이 켜지고 값 하나를 보이는 상태 패널은 값 없음이 됐다. 최근 대사 상태·마지막 성공 패널은 임시 DB에 대사 실행 행 하나를 직접 넣어 표시만 확인했다(대사를 실행한 것이 아니다).

최종 검토 뒤 같은 방식의 빈 볼륨에서 다시 띄워 확인했다(2026-12-26). `8081/actuator/health`는 200 `UP`이었다. Basic 인증을 끈 Grafana에서 익명 대시보드 화면과 데이터 소스·대시보드 프로비저닝은 그대로였고, `admin`/`admin`으로는 관리 API를 쓸 수 없었다. 최근 대사 상태 패널은 대사 실행 행을 직접 넣어 `FAILED`(빨강), `SUCCEEDED`(초록), `RUNNING`(중립 색)의 표시를 확인했고, 행이 없을 때는 "데이터 없음"이었다. `ABANDONED`는 화면에서 확인하지 않았다. "타임아웃·실패 사유" 패널의 예외(`outcome="EXCEPTION"`) 줄은 실제로 만들지 않고 `promtool`로 식만 확인했다.

#### 전체 확인

`./gradlew --offline --init-script <힙 2GB 초기화 스크립트> :mock-gateway:test --rerun :test --rerun`(2026-12-26): 앱 1678건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0.

#### 설계·계획·구현 리뷰

- 설계서 Codex 리뷰: 3회 모두 FAIL. 지적 15건(높음 1·중간 9·낮음 5)을 모두 반영했고 기각은 없다. 3회차 지적 3건의 수정은 다시 검증받지 않았다.
- 구현 계획서 Codex 리뷰: FAIL, FAIL, PASS. 지적 21건(높음 4·중간 11·낮음 6)을 모두 반영했고 기각은 없다. 마지막 낮음 2건의 수정은 다시 검증받지 않았다.
- 구현 리뷰: Task마다 별도 검토를 받고 병합 전에 전체 브랜치를 검토했다. 전체 검토의 지적은 중요 1건(최초 결과 지표의 예외 차단을 지키는 테스트가 없음)과 경미 6건이었다. 경미 1건(규칙·대시보드의 라벨 값 자동 대조)은 후속으로 남기고 나머지와 Task 검토에서 미룬 경미한 지적을 고쳐 다시 검토받았다. V14 이관 테스트의 도우미 중복도 후속으로 남겼다.
- 구현 Codex 리뷰: FAIL, PASS(2회). 지적은 5건(중간 1·낮음 4)이다. 4건을 반영했고, 설정에 없는 결제사의 예외가 호출 지표에 집계된다는 낮음 1건은 기각했다(미확정 시도의 결제사가 설정에 없으면 기동을 거부하고 취소는 호출 전에 거절된다). 2회차 낮음 2건은 문구와 한계 기록으로 반영했고 다시 검증받지 않았다.

### Phase 5c 배치 결정 (2026-12-27)

설계: `docs/superpowers/specs/2026-12-26-phase5c-batch-100k-design.md`. 계획: `docs/superpowers/plans/2026-12-26-phase5c-batch-100k.md`. 측정 결과: `docs/performance/phase5c-settlement-batch.md`. 정상 10만 건의 ②~⑥ 합계는 중앙값 56.06초(목표 600초)이고 lease 간격은 가장 긴 것이 6.56초(목표 60초)다. 개발용 노트북의 값이며 운영 성능을 뜻하지 않는다. DB 마이그레이션, 새 실행 의존성, Mock 변경은 없다.

#### 사용자 결정 (2026-12-26)

| 정한 것 | 선택 | 배제한 것과 이유 |
|---|---|---|
| 시간 목표 | ②~⑥ 합계 10분, lease가 연장되지 않는 구간 1분 | — |
| 어디까지 고치나 | 기준을 정하고 통과할 때까지. 건별 조회를 묶음 조회로 바꾸고 판정·해시는 그대로, 그룹 하나는 한 트랜잭션 | 인덱스와 쿼리만: 마감이 10만 건을 끝내지 못한 채 남는다. 그룹 안 이어 하기와 병렬 처리: 4c의 마감 설계와 테스트를 다시 해야 한다 |
| 측정 방식 | 별도 compose에 실제 앱 jar를 띄우고 스크립트가 운영 API를 부른다(`bench/settlement`) | Testcontainers 기반 Gradle 태스크: 프로세스 종료를 흉내만 낸다. 청구 결과를 만들어 넣고 ②부터: 전체 처리 시간이라 말할 수 없다(반복 측정용 옵션으로만 둔다) |

#### 설계하면서 정한 것

| 정한 것 | 이유 |
|---|---|
| 사실을 500건씩 묶어 읽고 판정은 지금의 Java 규칙으로 | 규칙이 한 곳에 남는다. SQL로 옮기면 두 곳에 생기고, flush 설정만 바꾸면 건별 조회가 남아 목표를 채우지 못한다 |
| 청구 생성(①의 앞부분)도 고친다. 전송은 그대로 | 5만 건 생성이 84.7초라 1분을 넘는다. 건별 전송은 이중 청구 방지와 무응답 중단이 기댄다 |
| 대사의 커밋 단위를 1건에서 500건으로(`settlement.reconcile.chunk-size` 신설) | 건별 커밋을 없애려면 필요하다. 중간에 실패하면 그 묶음의 이슈가 함께 롤백되고, 앞서 커밋한 묶음은 남으며 다음 대사가 다시 본다. 훅도 묶음마다 한 번 불린다 |
| 마감 청크(`settlement.close.chunk-size`) 기본값 20 → 1 | 20이면 하루의 그룹 전부가 한 트랜잭션에 든다. 결과에는 영향이 없다 |
| 준비·청크·청구 생성 트랜잭션은 커밋 직전에 lease를 한 번 더 연장 | 4c의 알려진 한계(트랜잭션이 lease보다 길면 살아 있는 실행이 `ABANDONED`가 될 수 있음)를 없앤다. 실행 행은 이미 잠겨 있어 잠금이 늘지 않는다 |
| 이슈 쓰기는 묶지 않고 JPA로 | 묶으려면 이슈의 상태 규칙을 SQL에 복제해야 한다 |
| 인덱스와 마이그레이션을 더하지 않음 | 원장 100만 행에서도 전체 스캔이 1분보다 훨씬 짧다 |

#### 구현하며 정한 것

- **여러 행 `INSERT`로 넣는 것**은 거래 수만큼 생기는 `provider_transaction_record`, `acquisition_record`, `acquisition_request`, `settlement_item_line`이다. 회차(`settlement_run`), 대상, 항목, 이슈처럼 적거나 상태 규칙이 있는 행은 JPA로 남겼다. ③과 입금 적재는 바꾸지 않았다.
- **묶음 `IN` 조회는 `FORCE INDEX`와 조인 순서(`STRAIGHT_JOIN`)를 지정한다.** `CardLedgerReader.findEntries`만 옵티마이저 힌트다. 이유는 둘이다. (1) 대량 적재 직후 InnoDB의 저장된 통계가 0행이면 조회가 테이블 전체나 결제사 접두를 훑어, 같은 코드의 ⑤가 13.0초에서 49.64초까지 흔들렸다. (2) 잠금을 거는 청구 조회는 인덱스를 지정하지 않으면 작은 테이블에서 요청하지 않은 청구까지 잠그는 것을 테스트로 확인했다. 새 인덱스는 없다. 대가는 인덱스 이름에 묶이는 것이다. `FORCE INDEX`는 이름이 바뀌면 조회가 실패해 `BatchPlanTest`가 잡지만, 옵티마이저 힌트는 경고만 낸다. 설계에는 없던 결정이다(설계 5.9의 "인덱스를 더하지 않는다"는 그대로다).
- **`SqlFailureSummary`는 JDBC 제약 위반의 제약 이름을 오류 메시지에서 뽑는다.** 여러 행 `INSERT`는 Hibernate 예외를 거치지 않아, 그대로면 로그에 제약 이름이 빠진다. 원인 체인에 Hibernate `ConstraintViolationException`이 없고 오류 코드가 1062, 3819, 1451, 1452일 때만 읽으며, 뽑은 이름은 기존 허용 목록을 거쳐 그 밖이면 `UNKNOWN`이다. 값은 남기지 않는다.
- 마감의 확정 트랜잭션(`SnapshotReader`)은 엔티티로 읽는 그대로다. 설계 5.5는 1분을 넘을 때만 바꾸도록 했고 ⑥의 최장 lease 간격이 6.56초였다.

#### 고친 기존 테스트

기대값을 바꾼 것은 마감 청크 기본값(`SettlementPropertiesTest`) 하나다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `SettlementPropertiesTest.closeChunkSizeDefaultsTo1AndRejectsZero` | 이름과 기본값 기대 20 → 1. 기본값과 같아져 헛도는 `chunk-size=1` 바인딩 단언은 7로 바꿈 | 기본값 변경 |
| `ReconcileJobTest` | 클래스에 `settlement.reconcile.chunk-size=1`, `partiallyCommittedReconcileShowsFailed`의 스텁을 `apply`에서 `applyAll`로 | 단위마다의 커밋과 훅에 기대는 테스트가 있다. 기대값은 그대로다 |
| `DayPlannerTest.preparedRunMakesPlanNeitherCloseNeededNorDone` | 중단 지점을 `eq(0)`에서 `eq(1)`로. 단언은 그대로 | 청크 기본값 1에서는 "항목이 모두 커밋되고 확정만 남은" 지점이 둘째 청크 뒤다 |
| `AuthorizationReconcileTest.providerNameIsMatchedByExactBytes` | `read` 호출을 `readAll`로 | `read`가 없어졌다. 기대값은 그대로다 |
| `IssueCloseServiceTest`, `SettlementJobRunnerTest` | 각자의 잠금 대기 도우미를 지우고 `support/LockWaits`를 씀 | 사본 제거. 단언, 순서, 시간 상한은 그대로다 |

#### 알려진 한계(5c에서 고치지 않음)

- 그룹 하나는 여전히 한 트랜잭션이다. 마감이 그룹 중간에 죽으면 그 그룹은 처음부터 다시 하고, 그룹이 수십만 건이면 1분을 다시 넘을 수 있다.
- 구성 거래와 대상 목록을 메모리에 올린다. 10만 건은 힙 2GB에서 확인했고 그 이상은 확인하지 않았다.
- 청구 전송은 건별이다(10만 건 ① 전체 829.85초). 줄이려면 결제사의 묶음 접수 계약이나 "연속 무응답" 규칙의 재설계가 필요하다.
- 이슈 쓰기는 이슈 수에 비례한다.
- 대사 도중에 커밋된 취소가 섞일 수 있는 틈이 묶음 하나의 시간으로 늘었다. 새 취소 원장은 다음 청구와 대사가 다시 본다.
- 적재 청크마다 `import_file`의 건수를 갱신하는데 같은 행에 원본(`content`)이 있어, `binlog_row_image=FULL`이면 갱신마다 원본이 두 번 기록된다(4a부터). 정상 10만 건의 적재에서 약 5.3GB(계산), 불일치 입력 전체에서 7.5GB(실측)였다.
- 통계가 0행일 때 `loadedAcquiredOfGroup`(그룹마다 한 번)은 결제사 접두를, `findWithoutRequest`와 `findInternalEntryIds`는 원장 전체를 읽는다. 묶음 조회가 아니라 그대로 두었다.
- 수치는 노트북 한 대의 값이고 측정은 CI에서 돌지 않는다. 시간의 회귀는 자동으로 잡히지 않는다.

#### 이월

- `import_file`의 원본을 별도 테이블로 옮기거나 건수를 따로 두어 binlog를 줄인다(마이그레이션 필요).
- 테스트만 쓰는 조회 정리: `ProviderTransactionRecordRepository.findByProviderAndKindAndExtTxId`, `AcquisitionRequestRepository`의 `findByProviderAndRequestIdForUpdate`·`findByPaymentEntryId`, `DepositRecordRepository.findLoadedByKey`. 지우려면 5c 이전 테스트의 단언을 옮겨야 한다.
- 미룬 테스트 보강: `DEPOSIT` 이슈 조회의 분할, 기존 이슈의 갱신·해소를 묶음 크기별로 비교, 지급 그룹 구성 거래의 500건 나눔, 청크 안 상충의 `detail`, 섞인 청크에서 새 행의 청구만 잠그는지, 승인 원장·승인 청구가 없는 취소.
- 측정 도구의 남은 minor: `stages.py` 분리, 캡처 쿼리와 검산의 단위 테스트, `CommitWatch`가 표본 하나로 중단함(정상인 긴 문장의 오탐 가능)과 `docker exec`의 제한 시간 없음, 중단 때 `SIGTERM` 뒤 `SIGKILL`을 건너뜀.

#### 전체 확인

전체 테스트: `./gradlew --offline :mock-gateway:test --rerun :test --rerun`(2026-12-27, 앱 코드 `f1e73a3`): 앱 1763건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0.

#### 설계·계획·구현 리뷰

- 설계서 Codex 리뷰: 3회 모두 FAIL. 지적 14건 가운데 13건을 반영하고 1건은 일부 기각했다(파일 ID `IN` 목록의 상한: 파일 수는 거래 수에 비례하지 않아 나누지 않고, 500 상한의 적용 범위를 거래·이슈 키로 좁혀 적었다). 3회차 수정은 다시 검증받지 않았다.
- 구현 계획서 Codex 리뷰: FAIL, FAIL, PASS. 지적 18건을 모두 반영했다. 마지막 회차의 수정은 다시 검증받지 않았다.
- 구현: Task마다 별도 검토를 받았고 병합 전에 전체 브랜치를 검토했다. 전체 검토는 "고친 뒤 예"(치명 0, 중요 2, 경미 3)였고 13건을 반영했다. 중요 둘은 ①의 시간·lease 간격을 재지 않는 것과 JDBC 쓰기의 제약 이름 누락이다.
- 구현 Codex 리뷰: 3회 모두 FAIL. 지적 15건은 전부 측정 도구이고 모두 반영했다. 앱 코드 지적은 없었다. 3회차 4건의 수정은 Codex가 다시 보지 않았고 서브에이전트가 재검토했다.
- 측정 중에 더한 실행 계획 수정(`f1e73a3`, `e44b978`)은 서브에이전트 리뷰만 거쳤고 Codex는 보지 않았다.
- 문서 Codex 리뷰: 1회차 FAIL(중간 2: 대사 청크 설정의 설명, 마감 준비 시간이 상한이라는 표시 누락. 낮음 2), 2회차 PASS(낮음 1). 모두 반영했고 기각은 없다. 2회차 낮음 1건의 문구 수정은 다시 검증받지 않았다.

### Phase 5d 부하·복구 결정 (2026-12-27)

설계: `docs/superpowers/specs/2026-12-27-phase5d-load-recovery-design.md`. 계획: `docs/superpowers/plans/2026-12-27-phase5d-load-recovery.md`. 측정 결과: `docs/performance/phase5d-payment-load-recovery.md`.

결제사 A의 5분 응답 유실 뒤 1분 안에 확정된 비율은 개선 전 32.1%(1회)에서 개선 후 100%(3회 모두)가 됐다. 전체 정지 5분은 97.7%, 97.7%, 100%로 목표(95%)와의 여유가 작다. 100 TPS까지의 p95 중앙값은 500ms보다 작다(가장 큰 것이 10 TPS의 176.2ms). 개발용 노트북의 값이며 운영 성능을 뜻하지 않는다. DB 마이그레이션, 새 실행 의존성, Mock 변경은 없다.

#### 사용자 결정 (2026-12-27)

| 정한 것 | 선택 | 배제한 것과 이유 |
|---|---|---|
| 목표 | 30초·2분·5분 장애 모두에서 결과가 있는 거래의 95% 이상이 1분 안에 확정. 새 결제가 없어도 같다. 100 TPS까지 p95 500ms 이하. 중복 승인·원장 불일치 0 | — |
| 긴 장애 뒤의 1분 | 결제사가 살아나면 밀린 조회를 앞당긴다 | 재고 기록만: 긴 장애의 비율이 낮게 남는다. 간격 상한을 30초로: PDF 값과 달라지고 죽은 결제사를 자주 두드린다 |
| 살아난 것을 아는 법 | 조회 응답과 회로 닫힘을 보고, 더해서 결제사마다 밀린 거래 한 건을 30초 간격으로 조회(정찰) | 응답과 회로만: 새 결제가 없으면 최대 6분을 기다린다. 상태 확인 API: 결제사 계약에 없다 |
| 측정 중의 전원 | 배터리로도 잰다(측정 중에 바꿈) | 설계는 전원 연결이었다. 배터리 회차는 결과 문서에 밝혔다 |

#### 설계하면서 정한 것 (설계 4.3)

| 정한 것 | 이유 |
|---|---|
| 복구 작업자를 결제사마다 한 줄로 나눈다 | 죽은 결제사가 멀쩡한 결제사의 복구를 막지 않게 한다 |
| 정찰에 답이 없으면(`NO_RESPONSE`) 그 작업의 횟수와 다음 시각을 바꾸지 않는다. 믿을 수 없는 답이면 보통 조회처럼 재예약한다 | 정찰이 PDF의 간격을 앞지르거나 늦추지 않는다 |
| 앞당기기는 결제사가 살아 있는 동안 30초마다 남은 것을 확인한다 | 살아난 순간 다른 작업자가 쥐고 있던 작업을 놓치지 않는다 |
| 루프가 마지막으로 답을 본 시각보다 먼저 실패한 작업만 당긴다 | 장애를 아직 모르는 인스턴스가 장애 중에 밀린 작업을 계속 당기지 않게 한다 |
| 결제사가 다시 답한 뒤 "기록 없음"·"처리 중"이면 간격을 15초부터 다시 센다 | 장애 때 늘어난 횟수 때문에 5분을 더 기다리지 않게 한다 |
| 응답 없음(`NO_RESPONSE`)과 그 밖의 조회 실패를 저장할 때부터 구분한다 | 특정 거래만 깨진 응답이나 4xx를 받는 것을 결제사 장애로 보지 않는다 |
| `RecoveryStuck`은 수치만 고치고, 5분 장애까지 조용하면 된다 | 결제사와 작업자의 문제를 가르는 새 지표는 5분 목표에 필요하지 않다 |
| 한 번에 채운 실행 뒤에는 쉬지 않고 잇는다 | 수백 건이 밀려도 남은 30초 안에 끝내기 위해서다 |
| 장애는 "응답 유실"로 판정하고 "전체 정지"는 함께 기록한다 | 전체 정지에서는 결제사가 요청을 처리하지 못해 결과가 있는 거래가 거의 없을 수 있다 |

#### 구현하며 정한 것

| 정한 것 | 이유와 대가 |
|---|---|
| 정찰 대상은 실행 시각이 아직 안 된 작업 중 마지막 확인(`updated_at`)이 가장 오래된 것. 설계 5.3의 문장도 고침 | 다음 실행 시각 순이면 한 거래만 계속 5xx를 받을 때 정찰이 거기에 묶여, 살아난 것을 최대 약 6분 모른다. 그 거래가 약 30초마다 조회되는 것은 남는다(한계) |
| 루프 하나의 실행을 잠금(`tryLock`)으로 감쌈 | 멈춘 뒤 남은 옛 스레드와 새 스레드가 같은 결제사를 겹쳐 부르지 않게 한다 |
| 종료로 중단된 스레드는 새 작업도 정찰 대상도 선점하지 않는다 | 그 조회는 바로 실패해 `NO_RESPONSE`로 잘못 남고 횟수가 는다 |
| 종료 대기의 상한에는 `System.nanoTime()`을 쓴다 | 업무 시각이 아니고 테스트 시계는 흐르지 않는다. 주입한 `Clock` 원칙의 예외다 |
| 운영 루프가 쓰지 않는 `runOnce(owner)` 계열은 지우지 않고 주석을 달았다 | 지우면 인수 테스트를 포함해 많은 기존 테스트를 고쳐야 한다. 죽은 코드가 남는다 |
| 결제사에 보내지 않은 시도(`CIRCUIT_OPEN`·`BULKHEAD_FULL`·`CONNECT_FAILED`)는 측정의 분모와 기한 위반에서 빼고 따로 센다 | 결제사에 보내지 않아 미확정이 아니다 |
| 조건을 연달아 3회가 아니라 묶음으로 섞어 잰다 | 시간에 따른 Mac 상태가 한 조건에 몰리지 않고, 끊겨도 완전한 묶음이 남는다 |
| 배터리로 잰 회차는 다시 재지 않았다 | 응답 유실의 복구 시간은 눈에 띄는 차이가 없었다. 가장 나빴던 한쪽 느림 2회차는 배터리였고 원인은 모른다. 전원의 영향을 놓칠 수 있어 결과 문서에 조건을 밝혔다 |
| 알림 수치를 하나도 바꾸지 않았다 | 정상 부하에서 켜짐이 없었고, 5분 장애 12회에서 `RecoveryStuck`이 켜지지 않았다(식 최댓값 58.0초 / 기준 60초). 수치를 바꾸지 않아 재측정도 하지 않았다 |

#### 고친 기존 테스트

`git diff b68e249 HEAD -- src/test`로 확인했다. 설계가 예상한 "통신 실패를 `INQUIRY_FAILED`로 기대하는 테스트"의 기대값은 바꿀 일이 없었다.

| 테스트 | 고친 것 | 이유 |
|---|---|---|
| `PaymentLabApplicationTests` | 이름은 두고 단언을 스케줄러 풀 크기 2에서 `recovery-A`·`recovery-B` 스레드의 존재로 바꿈. `@DirtiesContext` 추가 | 복구가 `@Scheduled`를 떠나 전용 스레드에서 돈다. 캐시에 남은 컨텍스트의 스레드가 다른 테스트에 섞이지 않게 닫는다. 스케줄러 풀 크기 설정(2)을 지키는 테스트는 없어졌다 |
| `HttpPaymentGatewayTest` | 조회 `Failed` 기대값에 종류(`NO_RESPONSE`)를 더함. 사유 문자열은 그대로 | 결과 타입이 응답 없음과 믿을 수 없는 답을 싣는다 |
| `ClaimMetricsTest` | 지표를 `provider` 라벨로 찾음. 생성자와 호출 인자 변경. 기대 건수는 그대로 | 선점 지표가 결제사별이 됐다 |
| `RecoveryParkingTest`, `RecoveryPropertiesTest`, `RecoveryLeaseCheckTest`, `RecoveryWorkerRegistrationTest` | 생성자 인자 추가(등록 테스트의 처리기 흉내에는 `signal` 메서드) | `probe-interval`, 결제사 목록, 처리기의 신호가 더해졌다 |

`RecoveryTaskTest`, `ProviderReferenceGuardTest`, `OpsRecoveryTaskApiTest`, `RecoverySchedulerTest`는 테스트를 더하기만 했다.

#### 알려진 한계(5d에서 고치지 않음)

- 전체 정지 5분에서 늦은 세 건이 모두 1분을 넘으면 93%로 목표에 못 미친다(계산. 회차마다 약 2~7%, 가정은 결과 문서).
- `RecoveryStuck`은 5분 장애에서 식의 최댓값(58.0초)과 기준(60초)의 차이가 2초다(알림은 60초를 넘은 상태가 2분 이어져야 켜진다). DB를 1초마다 직접 본 적체 나이는 61.7초까지 갔다. 더 긴 장애(완전한 장애 20분쯤, 계산)에서는 켜질 수 있다.
- 결제사 하나의 복구는 인스턴스마다 한 줄이다. 부분 장애에서 회로가 열리지 않으면 미확정이 쌓이고, 수백 건이면 1분을 넘을 수 있다. 회로는 승인에만 걸린다.
- 한 거래만 계속 5xx를 받고 다른 정찰 대상이 없으면 약 30초마다 그 거래를 조회한다.
- 정찰은 인스턴스마다 한다. 상태는 메모리에 있다.
- 정찰하던 인스턴스가 죽으면 그 거래는 lease 30초와 다음 확인을 기다려 1분을 넘을 수 있다.
- 결제사가 결과를 여러 번의 재조회보다 늦게 기록하면 1분을 넘을 수 있다.
- 정상 부하와 장애 모두 노트북 한 대의 값이다. 일부 회차는 배터리로 쟀다. 여러 인스턴스는 재지 않았다.
- `RecoveryClaimFailing`, `ConnectionPoolExhausted`, `PaymentApiSlow`, `RecoveryStuck`은 켜지는 쪽을 실측으로 확인하지 않았다.

#### 이월

- 운영이 쓰지 않는 `runOnce(owner)`, `claimNext(owner)` 계열과 `claimNextDue` 쿼리의 정리(별도 커밋).
- 후보 조회의 인덱스(필요하면). `(state, next_run_at)` 인덱스에는 결제사가 없고 정찰 후보의 `updated_at` 정렬에 맞는 인덱스도 없다. 400건 적체에서 느린 징후는 없었고 실행 계획은 보지 않았다.
- 부분 장애에서 미확정이 수백 건 쌓이면 한 줄 처리로 1분을 넘을 수 있다. 결제사 안의 병렬 처리나 부분 장애의 감지는 다음에 본다.

#### 전체 확인

전체 테스트: `./gradlew --offline --parallel :mock-gateway:test --rerun :test --rerun`(2026-12-28, 앱 코드 `06a9e3b`): 앱 1864건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0. 측정 도구의 단위 테스트는 `bench/payment` 61건, `bench/settlement` 58건 통과.

#### 설계·계획·구현 리뷰

- 설계서 Codex 리뷰: 3회 모두 FAIL. 지적 16건을 모두 반영했다. 마지막 3건의 수정은 다시 검증받지 않았다.
- 구현 계획서 Codex 리뷰: FAIL, FAIL, PASS. 지적 18건을 모두 반영했다.
- 구현: Task마다 별도 검토를 받았고 측정 전에 전체 브랜치를 검토했다(중요 0, 경미 5).
- 구현 Codex 리뷰: 3회 모두 FAIL. 지적 12건 가운데 10건을 고치고, 1건(측정 도구의 시각 정밀도)은 `bench/payment/README.md`에 한계로 적었고, 1건은 기각했다(정찰 선점 도중에 실행 시각이 지날 수 있다는 것. 정찰은 정해진 조회에 더하는 한 건이라 직후에 예정된 조회가 오는 것은 설계 5.3대로다. 3회차에서 Codex도 동의했다). 앱 코드 지적은 1회차 2건, 2회차 1건(기각한 것)이고 3회차에는 없었다. 3회차 3건의 수정은 Codex가 다시 보지 않았고 컨트롤러가 확인했다.
- 측정 중에 고친 검산 SQL(`74a548a`): 7만 건의 실제 데이터에서 결과가 같고 빠진 원장 한 건을 잡는 것을 확인했다. 문서 Codex 리뷰가 함께 봤고 지적은 없었다.
- 문서 Codex 리뷰: FAIL(중간 4, 낮음 4), FAIL(중간 1, 낮음 1), PASS(낮음 2). 지적 12건을 모두 반영했고 기각은 없다. 전체 정지의 미달 확률을 2\~3%에서 2\~7%로 바로잡은 것이 가장 크다. 3회차 낮음 2건의 문구 수정은 다시 검증받지 않았다.

### Phase 5e 문서 결정 (2026-12-28)

설계: [Phase 5e 설계](../superpowers/specs/2026-12-28-phase5e-report-adr-demo-design.md). 계획: [Phase 5e 계획](../superpowers/plans/2026-12-28-phase5e-report-adr-demo.md). 앱과 Mock의 동작은 바꾸지 않았다.

- **접근 선택(사용자, 2026-12-28):** README를 새로 짜고 나머지 내용은 옮긴다. README를 두고 소개 문서만 더하는 안은 첫 화면이 그대로라서, 소개용 웹 페이지는 같은 내용을 두 곳에서 관리하게 돼서 고르지 않았다.
- **독자 가정(작성자):** 이 저장소를 처음 보는 개발자가 혼자 5분쯤 훑어본다. 그래서 첫 화면에 문제, 해법, 결과를 둔다.
- **옮긴 것:** 옛 README의 "사전 요구사항"부터 끝까지를 [운영 안내](../operations.md)로 옮겼다. 절 이름은 그대로다. 설계·계획 링크는 새 README의 표로 옮겼다. 테스트 대응표는 [테스트 리포트](../test-report.md), 중요한 결정 10개는 [ADR](../adr/README.md)에 새로 정리했다.
- **시연에 앱 컨테이너를 넣음:** 설계 제안서 p.16은 앱까지 구성하라고 했으나 개발용 `docker-compose.yml`에는 앱이 없다. 시연 전용 compose 프로젝트 `paylab-demo`(`demo/`)가 MySQL, Mock A·B, 앱을 띄운다. 개발용 compose는 바꾸지 않았다.
- **대응표의 "없음" 항목:** 불변식 I-01\~I-06과 시나리오 T01\~T11 가운데 테스트가 통째로 없는 항목은 없다. 일부만, 또는 명세와 다른 방법으로 확인한 항목은 [테스트 리포트](../test-report.md)에 적었다.

#### 전체 확인

- 전체 테스트(2026-12-28, 커밋 `b600d72`): 앱 1864건, mock-gateway 152건, 실패 0. 옮긴 `runbook`의 규칙 검사(`promtool`)는 여기에 든 `AlertRulesTest`가 돌린다.
- 시연: 새로 clone한 폴더에서 성공했다. 이미지와 Gradle 의존성 캐시는 있던 상태였다. 캐시가 전혀 없는 첫 실행은 확인하지 않았다.

#### 설계·계획·구현 리뷰

- 설계 Codex 리뷰: FAIL(중간 3, 낮음 3), PASS(낮음 1). 계획: FAIL(높음 2, 중간 5, 낮음 4), PASS. 모두 반영했고 기각은 없다.
- 구현 Codex 리뷰: FAIL(중간 8, 낮음 6), FAIL(중간 2, 낮음 2), PASS(낮음 2). 가장 큰 것은 복구가 같은 요청 ID로 승인을 다시 보내도 시연이 통과하던 것이다. Mock이 기존 행을 돌려줘 건수로는 보이지 않으므로 승인 요청 횟수를 센다. 승인을 일부러 한 번 더 보내면 실패하는 것을 확인했다.
- 고치지 않은 것(3회차 낮음): 시연의 잠금 파일 `/tmp/paylab-demo.lock`은 처음 실행한 사용자의 것이라, 같은 컴퓨터의 다른 사용자는 그 파일을 지워야 시연을 돌릴 수 있다. 3회차에서 고친 ADR 0002의 한 문장은 다시 검증받지 않았다.

### Phase 6a 채널 격리 결정 (2026-12-31)

설계: [Phase 6a 설계](../superpowers/specs/2026-12-30-phase6a-channel-isolation-design.md). 계획: [Phase 6a 계획](../superpowers/plans/2026-12-30-phase6a-channel-isolation.md). 결과: [측정 결과](../performance/phase6a-channel-isolation.md), [ADR 0011](../adr/0011-reserve-slots-for-pos.md). DB 마이그레이션, 새 실행 의존성, Mock 변경은 없다. 결제사에 보내는 본문과 결제 API의 요청·응답 형식은 바꾸지 않았다.

#### 사용자 결정

- **격리 방식(2026-12-30):** 결제사당 전체 20건을 함께 쓰되 온라인은 16건까지만 쓴다. 완전 분리(온라인 16, 매장 4)는 온라인이 한가해도 매장이 4건을 넘지 못해, 매장용 인스턴스는 운영 부담이 크고 DB를 여전히 함께 써서 고르지 않았다.
- **측정 조건 변경(2026-12-31):** 지연 100ms에서는 승인 한도보다 커넥션 풀이 먼저 막혀 결제사 지연을 300ms로 늘렸다(설계 6.6). 커넥션 풀은 따로 실험한다. 판정 기준의 비율, p95, 횟수는 바꾸지 않았다.

#### 설계하면서 정한 것

| 정한 것 | 이유 |
|---|---|
| 매장 몫의 크기는 4 | 매장 초당 5건, 지연 100ms면 평균 0.5건이 동시에 처리된다(계산). 온라인이 잃는 몫은 20%다(계산) |
| 코드 기본값은 0(끔). 켜는 조건을 모두 채울 때만 `application.yml`에 4를 적는다 | 효과를 재기 전에 동작을 바꾸지 않는다 |
| 온라인 상한을 먼저 얻고, 돌려줄 때는 전체 한도를 먼저 돌려준다 | 거꾸로 하면 상한에 걸릴 온라인 요청이 전체 자리를 잠깐 쥐어 매장이 거절될 수 있다 |
| 온라인 상한에 걸려도 사유는 `BULKHEAD_FULL` | 보내지 않았고 우회할 수 있다는 뜻이 같다 |

#### 판정과 결정

- 기준선, 과부하 확인, 재현, 목표는 참이고 **회귀 없음은 거짓**이다. 지연 100ms, 온라인 200건에서 매장 몫 4일 때 온라인 24,001건 중 15건이 한도 때문에 실패했고, 0일 때는 실패가 없었다.
- 따라서 **설정을 켜지 않는다.** 미리 정한 기준을 결과에 맞춰 바꾸지 않는다.

#### 알려진 한계(6a에서 고치지 않음)

- 지연 100ms에서는 온라인 초당 300건을 걸었을 때 처리량이 약 250건에서 멈추며 커넥션 풀이 먼저 막힌다(무효 회차라 병목의 근거로만 쓴다). 매장 몫은 이것을 해결하지 않고, 그 부하에서의 격리는 재지 않았다.
- 매장 몫은 4만 쟀다. 더 작은 값의 결과는 모른다.
- 1단계와 회귀 확인은 조건마다 한 번씩 쟀다(처음 1단계의 300건은 두 번).
- 매장이 몰리는 경우, 포인트를 쓰는 결제, 여러 인스턴스는 재지 않았다.
- 매장 몫은 인스턴스마다 따로 적용된다. 회로, DB, 커넥션 풀, 요청 스레드는 두 채널이 함께 쓴다.

#### 전체 확인

- 전체 테스트(2026-12-31 00:16~00:23, 커밋 `e04aed5`): 앱 1,883건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0. 그 뒤의 `0134e1a`, `f25f985`는 기존 테스트의 단언과 그에 쓰는 관측 코드를 보강하고 도우미를 옮긴 것이며, 바뀐 클래스를 다시 돌려 통과했다. `src/main`은 `e04aed5` 뒤로 바뀌지 않았다.
- 마지막 전체 실행(2026-12-31 23:58, 커밋 `dbe5a57`): 2,035건 중 1건 실패. 4c와 5a에서 본 `OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`의 `point_lot` 삽입 교착이 다시 났다. 그 클래스를 세 번 다시 돌리니 모두 통과했다. 원인은 아직 고치지 않았다.
- 측정 도구의 단위 테스트: `bench/payment` 88건 통과(2026-12-31).

### 포인트 적립 교착 수정 (2027-01-01)

`OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`가 `point_lot` 삽입의 교착으로 가끔 실패하던 것(4c, 5a, 6a의 기록)을 조사해 고쳤다. 테스트만의 문제가 아니라 앱에도 있던 결함이다.

#### 원인

같은 `earnRef`를 넣는 두 트랜잭션이 유일 인덱스 `uk_point_lot_earn_ref`의 중복 검사에서 같은 자리의 공유 잠금을 함께 얻는다. 이어서 둘 다 그 자리에 삽입하려고 삽입 의도 잠금을 요청하는데, 상대가 쥔 공유 잠금에 막혀 서로를 기다린다(InnoDB의 교착 보고서로 확인). 그렇게 되는 길은 둘이다.

| 길 | 재현 |
|---|---|
| 먼저 넣은 트랜잭션이 롤백되고, 같은 `earnRef`로 기다리던 서로 다른 회원의 적립 둘이 함께 깨어난다. 운영에서도 생길 수 있다 | 20회 중 20회 |
| 지운 `earnRef`의 삭제 표시 행이 아직 정리되지 않았다. 앱은 `point_lot`을 지우지 않으므로 `DELETE`로 비우는 테스트에서만 생긴다 | 200회 중 9회. 쓴 적 없는 `earnRef`면 200회 중 0회 |

같은 회원의 적립은 계정 행의 잠금에서 먼저 줄을 서므로 첫째 길로 교착되지 않았다(20회 중 0회). 어느 쪽이든 희생된 트랜잭션은 모두 롤백되어 두 번 적립되지는 않지만, 진 쪽이 409가 아니라 서버 오류를 받았다.

#### 결정

- **교착(MySQL 1213)도 새 트랜잭션에서 다시 시도한다.** 원래 있던 `uk_point_lot_earn_ref` 위반의 재시도와 합쳐, 첫 시도를 포함해 최대 3번이다. 다른 유일 제약 위반은 다시 시도하지 않는다. 교착 뒤에 이긴 쪽이 커밋하기 전에 다시 들어가면 이 유일 제약 위반을 이어서 받을 수 있어 재시도 한 번으로는 모자란다.
- 잠금 대기 시간 초과(1205)는 이미 오래 기다린 것이라 다시 시도하지 않는다.
- 첫째 길을 그대로 만드는 테스트를 더했다. 교착이 실제로 났는지 서버의 교착 횟수로 확인한다. 가끔 실패하던 테스트는 다른 테스트가 쓰지 않는 `earnRef`를 쓴다. 단언은 바꾸지 않았다.

#### 고치지 않은 것

- 결제 요청은 주문 행을 먼저 잠가 같은 주문의 요청이 줄을 선다. 서로 다른 주문이 같은 멱등키를 함께 쓰고 첫 요청이 롤백되면 `idempotency_request`에서 비슷한 교착이 날 수 있다고 본다(추정, 재현하지 않음). 결제사에 보내기 전의 트랜잭션이라 승인은 나가지 않는다.

#### 확인

- 전체 테스트(2027-01-01 00:33~00:40, 커밋 `2264219`): 앱 1,889건, mock-gateway 152건, 실패 0, 오류 0, 건너뜀 0. `OpsPointApiTest`는 따로 5회 이어서 돌려 모두 통과했다.
- Codex 리뷰: 1차 PASS, 지적 없음.

### Phase 6b 부분 취소 결정 (2027-01-01)

설계: [Phase 6b 설계](../superpowers/specs/2027-01-01-phase6b-partial-cancel-design.md). 계획: [Phase 6b 계획](../superpowers/plans/2027-01-01-phase6b-partial-cancel.md). 결과: [측정 결과](../performance/phase6b-partial-cancel.md), [ADR 0012](../adr/0012-one-cancel-at-a-time.md). 마이그레이션은 앱 `V15__partial_cancel.sql`, Mock `V5__partial_cancel.sql`이다. 새 실행 의존성은 없다.

#### 사용자 결정

- **취소를 처리하는 방식:** 한 결제에서 진행 중인 취소는 최대 1건이다. 여러 건 동시 진행과 품목 없이 금액만 받는 안은 고르지 않았다([ADR 0012](../adr/0012-one-cancel-at-a-time.md)).

#### 설계하면서 정한 것

| 정한 것 | 이유 |
|---|---|
| 금액 확정본(품목마다 상품 할인, 쿠폰, 포인트, 카드 부담액을 확정한 기록)은 결제 TX1에서 만든다. 결제 하나에 하나 | 결제 요청에 이미 카드와 포인트 금액이 있다. 환불액은 주문의 지금 가격이 아니라 확정본으로 정한다 |
| 품목은 주문 Stub의 표 `order_item`에 둔다. 품목이 없으면 확정본을 만들지 않는다 | 결제 요청이 품목 가격을 정하게 하지 않는다. 기존 주문의 동작을 바꾸지 않는다 |
| 쿠폰은 할인 후 금액에, 포인트는 쿠폰까지 뺀 낼 금액에 비례해 나눈다. 버림 뒤 남는 원은 나머지가 큰 품목부터, 같으면 `item_ref`의 UTF-8 바이트 순으로 1원씩 준다 | 합이 원래 금액과 정확히 같고 카드 몫이 음수가 되지 않는다 |
| 낼 금액이 0인 품목은 혼자 취소할 수 없다. 낼 금액이 있는 품목과 함께 고를 수 있고, 남아 있으면 마지막 취소에 함께 넣는다 | 결제는 `CANCELED`인데 품목이 영구히 남는 것을 막는다 |
| 부분 취소 뒤 결제 상태는 `PAID`를 유지하고 취소 누적액을 함께 보인다 | 새 상태를 만들면 복구, 결제사 참조 검사, 새 결제 판정이 모두 바뀐다 |
| 카드 승인액의 일부만 취소됐으면 매입은 승인 원금으로, 취소분은 취소 건마다 환불로 청구한다. 매입 전에 카드 승인액이 **전액** 취소된 것만 상계한다 | 원장 한 건에 청구 한 건이라는 규칙을 지킨다 |
| 포인트는 만료가 늦은 적립분부터 복원한다 | 쓸 때는 만료가 빠른 것부터 썼다. 고객이 잃는 포인트가 적다 |
| 전액 취소도 취소 건(`payment_cancel`) 표에 남긴다 | 경로가 하나여야 재생, 복구, 검산 규칙도 하나다 |
| 보상 취소는 취소 건을 만들지 않고 카드 전액을 취소한다 | 고객 취소가 아니다 |

#### 같은 키 재생 규칙의 변화

- 멱등 행이 취소 건을 가리키고, 재생의 응답은 결제 상태가 아니라 **그 취소 건의 상태**로 정한다. 진행 중이면 202, 완료면 200, **거절(`REJECTED`)이나 미처리(`NOT_PROCESSED`)로 닫혔으면 422 `CANCEL_REJECTED`**다.
- 결제 상태로 정하면, 부분 취소에 성공한 결제는 `PAID`라서 성공한 취소에 422를 주고, 다음 취소가 진행 중이면 끝난 취소에 202를 준다.
- **품목이 없는 결제에도 적용한다.** 지금까지와 달라지는 경우: 키 A의 취소가 거절되거나 미처리로 닫힌 뒤 키 B로 다시 취소하면, A의 재전송은 B의 상태에 따라 202나 200이었지만 이제는 422다. A의 취소는 실제로 이뤄지지 않았으므로 이쪽이 맞다.
- 취소 건이 없는 옛 멱등 행은 지금처럼 결제 상태로 정한다.

#### 취소 요청 본문은 결제 요청보다 엄격하다

- 본문이 0바이트면 남은 것 전부의 취소다. 본문이 있으면 `Content-Type`이 JSON이어야 하고 `itemRefs`(1~100개, 중복 없음, 각 1~64자) 말고 다른 필드는 받지 않는다. 빈 목록, `{}`, `null`, 모르는 필드, 뒤에 붙은 값, 짝 없는 서로게이트는 400이다.
- 까닭: 취소는 "본문 없음"이 가장 큰 동작(전부 취소)이라, 본문을 잘못 읽으면 고객이 고르지 않은 것까지 취소된다. 결제 요청은 필드가 빠지면 실패하므로 같은 위험이 없다.
- **병합 전 검토에서 찾은 결함:** 품목 하나를 고른 `multipart/form-data` 요청이 빈 본문으로 읽혀 **전액이 취소됐다.** 프레임워크의 multipart 처리가 컨트롤러보다 먼저 본문을 읽었다. 검토에서 실제 HTTP 요청으로 재현했고, 설정(`spring.servlet.multipart.enabled: false`)과 코드(`CancelRequest`) 양쪽에서 막았다(`PartialCancelAcceptanceTest.multipartBodyWithLengthIsRejected`, `chunkedMultipartBodyIsRejected`).
- 남은 한계: 앞단이 본문을 먼저 읽는 것은 multipart, 길이(`Content-Length`)가 0보다 큰 요청, 길이를 알 수 없는 폼 형식만 잡는다. 그 밖의 형식으로 길이 없이 온 본문을 앞단이 먼저 읽는 경로는 지금 없지만, 생기면 전체 취소로 읽는다.

#### Mock 결제사 계약의 변화 (V5)

| 항목 | 전 | 후 |
|---|---|---|
| 원거래 하나의 성공한 취소 | 1건 | 합이 승인 금액 이하인 만큼 여러 건 |
| 승인 금액보다 작은 취소 | `REJECTED`(`AMOUNT_NOT_FULL`) | 성공. `AMOUNT_NOT_FULL`은 없앴다 |
| 성공한 취소가 없는데 승인 금액보다 큰 취소 | `REJECTED`(`AMOUNT_NOT_FULL`) | `REJECTED`(`AMOUNT_EXCEEDED`) |
| 성공한 취소가 있는 원거래의 새 취소 | 409 `ALREADY_CANCELED` | 요청 금액이 남은 금액보다 클 때만 409 `ALREADY_CANCELED`. 이 판정은 기한 검사보다 먼저다 |
| 기한이 지난 미기록 요청의 조회 | 다른 취소가 있으면 `CONFLICT` | 남은 금액이 **0일 때만** `CONFLICT`, 아니면 `NOT_FOUND_FINAL` |
| 매입 접수의 `ALREADY_CANCELED` 거절 | 취소가 있으면 | **전액** 취소된 원거래만. 부분 취소면 승인 원금으로 받는다 |

- "남은 금액"은 승인 금액에서 성공한 취소의 합을 뺀 값이다. 2b와 4a의 설계 문서는 당시의 기록이라 고치지 않는다.

#### 정산

- "취소 원장이 있다"를 모두 "`CANCEL` 원장의 합이 `AUTHORIZE` 원장 금액과 같다(전액 취소)"로 바꿨다. 매입 청구 생성, 전송 직전의 상계, `ALREADY_CANCELED` 거절의 정상 판정이 해당한다.
- 고치기 전에는 65,000원 가운데 26,000원을 취소하면 매입 청구가 통째로 상계됐다([측정 결과](../performance/phase6b-partial-cancel.md)).
- 청구 기한을 넘겨 청구한 환불에는 기존의 늦은 매입 규칙이 그대로 적용돼 `ACQUISITION_LATE`가 열리고, 그 지급 그룹은 운영자가 종결할 때까지 마감에서 빠진다. 새 규칙을 만들지 않았다. 매입 전 부분 취소는 청구를 두 번 이상(매입 응답이 유실되면 세 번) 실행해야 환불이 나가므로 이 경우가 생길 수 있다([운영 안내](../operations.md) "일별 실행 순서").

#### 구현하며 정한 것

- 취소 건 없이 `CANCELING`인 결제에 새 키의 취소가 오면 409 `CANCEL_IN_PROGRESS`다. V15가 그런 결제를 막아 정상으로는 생기지 않는다.
- 결제의 품목 금액 검증(422 `AMOUNT_MISMATCH`)은 라우팅(503) 뒤, 결제 행을 저장하기 전에 한다. 거부하면 아무 행도 남지 않는다.
- `SqlFailureSummary`의 허용 목록에 옛 제약 이름 `uk_payment_entry_leg_action`을 남겼다. 적용된 V4의 정의까지 대조하는 테스트가 있다.

#### 고친 기존 테스트

- 설계 5.9의 범위(Mock의 부분 금액 거절, 포인트 복원의 참조 형식과 입력, 유일 인덱스의 이름과 키 길이)에서 기대값을 바꿨다.
- 5.9에 없던 것 하나: `SettlementFileControllerTest`의 거절 입력을 400원 승인의 1원 취소에서 401원 취소로 바꿨다. "거절된 취소는 파일에 없다"는 뜻과 기대 문자열은 그대로다.

#### 알려진 한계(6b에서 고치지 않음)

- 앞 취소의 결과를 모르는 동안 같은 결제의 다음 취소는 409다.
- 누적 취소액이 원장의 합과 같다는 것은 DB 제약이 아니라 같은 트랜잭션의 코드와 I-03 검사가 지킨다. 대조 SQL은 [운영 안내](../operations.md) "취소 금액 대조"에 있다.
- 품목 가격은 주문 Stub의 값을 믿고 합계가 주문 금액과 맞는지만 본다.
- 앱 밖에서 원거래가 일부만 취소되면 취소 조회로는 알 수 없다. 승인 대사에서 내부에 없는 거래로 드러난다.
- 강제 종료 실험은 한 시점, 앱 한 대, "저장한 뒤 답을 늦춤" 장애 하나다. 커밋 뒤 결제사에 닿기 전에 죽은 취소는 3회 모두 없어서 `NOT_PROCESSED` 경로는 자동 테스트로만 확인했다.
- 품목 저장의 비용, 부분 취소가 섞인 정산의 시간, 청구를 만들고 보내는 ① 단계의 시간은 재지 않았다.

#### 전체 확인

- 전체 테스트(2027-01-01 17:39~17:49, 커밋 `c5d9f02`의 내용): 앱 2,033건, mock-gateway 162건, 실패 0, 오류 0, 건너뜀 0. 그 실행 뒤 커밋 전에 주석의 줄바꿈만 바꿨고, `c5d9f02` 뒤로 `src`와 `mock-gateway`는 바뀌지 않았다.
- 측정 도구의 단위 테스트: `bench/payment` 116건, `bench/settlement` 60건 통과.
- 강제 종료 3회, 정산 결과 대조, 10만 건 시간은 [측정 결과](../performance/phase6b-partial-cancel.md)에 있다.

#### 설계·계획·구현 리뷰

- 구현은 Task마다 검토를 받았고, 측정 전에 브랜치 전체를 검토받았다.
- Codex 코드 리뷰: 1회차 FAIL(중간 3, 낮음 2), 2회차 FAIL(중간 1), 3회차 PASS(낮음 1). 기각한 것 1건: 잔액이 `long` 상한에 가까운 계정의 복원 overflow는 이 단계 전부터 있었고 위 "Phase 3 포인트 결정"의 보류 항목에 기록돼 있다.

### Phase 6c 주문 서비스 분리와 Outbox 결정 (2027-01-02)

설계: [Phase 6c 설계](../superpowers/specs/2027-01-01-phase6c-order-outbox-design.md). 계획: [Phase 6c 계획](../superpowers/plans/2027-01-01-phase6c-order-outbox.md). 결과: [측정 결과](../performance/phase6c-order-outbox.md), [ADR 0013](../adr/0013-outbox-http-delivery.md). 마이그레이션은 앱 `V16__order_registration_and_outbox.sql`, 주문 서비스 `V1__order.sql`이다. 새 모듈 `order-service`를 더했고 새 실행 의존성은 없다.

#### 사용자 결정

- **결제가 주문 정보를 얻는 방식:** 주문 서비스가 결제할 주문을 결제 서비스에 미리 등록한다. 결제할 때마다 조회하는 안과 한 앱에서 스키마만 나누는 안은 고르지 않았다([ADR 0013](../adr/0013-outbox-http-delivery.md)).

#### 설계하면서 정한 것

| 정한 것 | 이유 |
|---|---|
| 결과는 Outbox에 저장하고 작업자가 폴링해 HTTP로 보낸다 | 받는 곳이 하나라 브로커 없이 보낸다. 커밋 뒤 바로 보내는 방식은 비교 대상으로만 만들었다 |
| 등록한 주문의 내용은 바꿀 수 없다. 다른 내용의 재등록은 409 | 변경과 결제 시작이 엇갈리면 두 서비스의 금액이 달라질 수 있다 |
| 이벤트는 결제 완료와 취소 완료 두 종류, 주문 서비스가 등록한 주문의 결제에만 저장한다 | SQL로 넣은 주문과 V16 전에 시작한 결제는 주문 서비스가 모른다 |
| 전송은 주문 서비스 주소를 설정했을 때만 한다 | 주소가 없어도 이벤트는 저장되고, 나중에 켜면 밀린 것부터 나간다 |
| 한 결제의 이벤트는 순서대로 보낸다 | 취소가 결제보다 먼저 도착하지 않게 한다 |
| 400·404·409·422는 격리하고, 그 밖의 실패는 횟수 제한 없이 다시 보낸다 | 다시 보내도 같은 결과와 잠깐의 장애를 나눈다 |
| 두 서비스는 코드를 공유하지 않는다. 등록 검증은 양쪽에 같은 규칙을 따로 둔다 | 서로의 배포에 묶이지 않게 한다. 대가로 규칙이 어긋날 수 있다 |

#### 구현하며 정한 것

- 주문 서비스의 상태 CHECK는 `PARTIALLY_CANCELED`와 `CANCELED`에도 `payment_id`를 요구한다.
- 두 서비스의 등록 검증은 본문 필드 모두 필수, 짝 없는 서로게이트 400, 128KB 상한까지 같다.
- **이벤트 본문의 모르는 필드는 거절하지 않고 무시한다.** 필수 필드와 `type`은 검사한다. 결제가 필드를 더해 먼저 배포해도 이벤트가 격리되지 않게 하려는 것이다. 대가로 이름을 잘못 쓴 선택 필드는 놓칠 수 있다.
- 같은 `registrationId`를 다른 주문 번호에 쓰면 409 `ORDER_CONFLICT`다. 500이면 주문 서비스가 결과를 모른다고 보고 계속 다시 보낸다.
- 전송 주소와 주문 서비스의 결제 주소는 사용자 정보와 쿼리가 없는 http(s)만 받고, 아니면 기동에 실패한다.
- 등록 비밀값은 있는데 전송 주소가 비면 기동은 하되 WARN을 남긴다.
- **V16 적용 뒤의 되돌리기는 코드로 막지 않는다.** 이미 배포된 이전 버전의 동작은 바꿀 수 없다. 적용 전 중단 절차와 대조 SQL로 다룬다([운영 안내](../operations.md) "배포 순서").

#### 설계에 더해 확인한 것

- 이전 버전(6b jar)은 V16이 적용된 DB에서도 뜬다. 그동안의 결제와 취소에는 이벤트가 없다(개발용 컨테이너에서 한 번 확인, [운영 안내](../operations.md) "배포 순서").
- 측정하다가 전부터 있던 경합을 찾았다. Spring 7.1.0 `MethodParameter.getParameterName()`이 앱이 뜨고 처음 겹친 요청에서 `null`을 돌려줄 수 있다. 이름을 적지 않은 `@PathVariable` 등에서만 생긴다. 세 모듈의 컨트롤러 인자 19곳에 이름을 적고, 빠뜨리면 실패하는 `HandlerArgumentNameTest`를 모듈마다 두었다(`aa109e3`). 애너테이션 없는 단순 인자와 `@RestController`가 아닌 컨트롤러는 이 테스트가 잡지 못한다(지금은 해당 없음).
- 주문 서비스나 Mock만 고쳐도 앱 테스트가 다시 돌도록, 두 jar를 앱 `:test`의 입력에 넣었다.

#### 알려진 한계(6c에서 고치지 않음)

- 주문이 먼저 취소되거나 만료된 뒤 결제가 완료되는 경우는 다루지 않는다. 등록한 주문의 내용은 바꿀 수 없다.
- 결제 요청에는 `registrationId`가 없다. SQL로 넣은 기존 주문과 번호가 겹치면 등록은 거절되지만 기존 주문은 결제된다.
- 주문을 만들 때는 결제 서비스가 필요하다.
- 전송 작업자는 결제와 커넥션 풀을 함께 쓴다. 계속 5xx를 받는 이벤트가 많으면 다른 이벤트도 늦어진다.
- 격리된 앞 이벤트가 쌓이면 선점 후보 조회가 쌓인 수에 비례해 느려진다([측정 결과](../performance/phase6c-order-outbox.md#막힌-이벤트가-쌓였을-때)).
- 주문 DB를 예전 시점으로 되돌리면 운영자가 대조 SQL로 찾아 다시 보낸다. 주문 행까지 사라진 주문은 되살리지 못한다.
- 보낸 이벤트는 지우지 않는다. 두 스키마는 한 MySQL 서버에 있다.

#### 전체 확인

- 전체 테스트(2027-01-02 01:41~01:51, 커밋 `aa109e3`의 내용): 앱 2,211건, mock-gateway 163건, order-service 104건, 합계 2,478건 실패 0, 오류 0, 건너뜀 0.
- 측정 도구의 단위 테스트: `bench/payment` 166건, `bench/settlement` 60건 통과.

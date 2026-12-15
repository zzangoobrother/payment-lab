# Phase 1 Task 6 코드 리뷰 — 결제 생성·조회 API

2026-12-16 · 검토 범위 `b68c473..32ddb2a` · API 구현 `01799e7` · 오류 응답과 소수 금액 처리 보완 `32ddb2a`

**Task 7 전에 P1 두 건과 P2 두 건을 반영한다. P3는 선택 사항이다.** [Task 6 계약](../plans/2026-12-14-phase1-payment-core.md#task-6-결제-api)을 기준으로 HTTP 요청 검증과 오류 응답을 보완한다. 기존 결제 상태별 응답 코드, 트랜잭션 경계, 소수 금액 거부, 토큰 마스킹과 오류 메시지의 요청 값 노출 방지는 유지한다.

## 리뷰 당시 재현 결과

기존 [PaymentApiTest](../../../src/test/java/com/paymentlab/payment/api/PaymentApiTest.java) 16개가 모두 통과했다. 별도 임시 MockMvc 테스트에서 아래 7건을 확인했다. 임시 테스트는 저장소에 포함되지 않았다.

POST는 각 사례마다 새 ONLINE 주문(80,000원)과 고유한 Idempotency-Key를 준비하고 다음 본문에서 한 항목씩 변경했다. orderRef는 해당 주문에 맞춘다.

```json
{"orderRef":"O-2001","channel":"ONLINE","legs":[{"method":"CARD","amount":80000}],"authToken":"mock-approve"}
```

| 입력 변경 또는 조회 요청 | 관측 결과 | 반영 후 기대 결과 |
|---|---|---|
| `"channel":0` | 201 PAID | 400 INVALID_REQUEST |
| `"method":0` | 201 PAID | 400 INVALID_REQUEST |
| `"amount":"80000"` | 201 PAID | 400 INVALID_REQUEST |
| 같은 Leg에 `"amount":1,"amount":80000` | 201 PAID, 80,000원 | 400 INVALID_REQUEST |
| `"authToken":true` | 201 PAID | 400 INVALID_REQUEST |
| 정상 본문 뒤에 `{}` 추가 | 400 INVALID_REQUEST | 기존 동작 유지 |
| `GET /v1/payments/abc` | 400, MockMvc 본문 비어 있음 | 400 INVALID_REQUEST |

## Claude Code 구현 체크리스트

먼저 PaymentApiTest에 회귀 테스트를 추가하고 수정 전 실패를 확인한다. 아래에서 거부할 모든 POST는 **HTTP 400, code가 INVALID_REQUEST, payment 행 0건, Mock 결제사 authorizeCalls 0회**를 함께 검증한다. 정상 주문과 유효한 헤더를 사용해 다른 검증 오류로 테스트가 통과하는 일을 막는다.

### P1 · 숫자 enum 거부

[PaymentRequest](../../../src/main/java/com/paymentlab/payment/api/PaymentRequest.java)의 channel과 [LegRequest](../../../src/main/java/com/paymentlab/payment/api/LegRequest.java)의 method에 숫자 0을 넣으면 각각 ONLINE과 CARD로 변환된다. 변환 후에는 @NotNull 검사를 통과한다. channel은 멱등성 범위에도 쓰인다.

- [x] [application.yml](../../../src/main/resources/application.yml)의 Jackson 설정에서 `spring.jackson.deserialization.fail-on-numbers-for-enums=true` 적용을 검토한다. 두 필드 모두 enum 이름만 허용한다.
- [x] 각 필드에 숫자 0과 1, 숫자 문자열 "0"과 "1"을 각각 보내 거부를 확인한다. 숫자 문자열까지 차단되는지 별도로 검증한다.

### P1 · 중복 JSON 필드 거부

중복 amount 중 마지막 값이 주문 금액과 일치하면 승인이 진행됐다. 요청을 읽는 구성 요소마다 다른 금액을 채택할 수 있다.

- [x] MVC가 사용하는 Jackson 파서에서 `STRICT_DUPLICATE_DETECTION`을 활성화하거나 동등한 방식으로 루트와 중첩 객체의 중복 키를 차단한다.
- [x] orderRef, authToken, legs 내부 method와 amount의 중복을 검증한다. 동일한 값의 반복도 포함한다. 중복 키가 직렬화 과정에서 사라지지 않도록 테스트 본문은 JSON 문자열로 직접 작성한다.

### P2 · 요청 필드 타입 제한

기존 계획에서 세부 변환 규칙을 모두 지정하지 않아 이번 리뷰에서 제안하는 계약 강화 항목이다.

- [x] orderRef와 authToken은 문자열, legs는 배열, amount는 양의 JSON 정수만 허용한다. 문자열 금액, 숫자·불리언 토큰 및 주문 참조값을 거부하는 테스트를 추가한다.
- [x] Jackson 타입 변환 설정 또는 요청 전용 역직렬화로 처리한다. 전역 설정을 변경하면 결제사 어댑터와 기존 API 테스트에 미치는 영향을 확인한다.

### P2 · 조회 ID 형식 오류도 ProblemDetail로 반환

- [x] [PaymentErrorHandler](../../../src/main/java/com/paymentlab/payment/api/PaymentErrorHandler.java)의 handleInvalidRequest 처리 대상에 `MethodArgumentTypeMismatchException`을 추가한다. 기존 고정 오류 문구를 사용한다.
- [x] `GET /v1/payments/abc`와 long 범위를 초과한 `GET /v1/payments/9223372036854775808`에서 HTTP 400, `application/problem+json`, 본문 status 400과 code INVALID_REQUEST를 검증한다. 유효한 숫자 ID에 해당하는 결제가 없으면 기존 404 PAYMENT_NOT_FOUND를 유지한다.

### P3 · 오류 응답 공통 검증 도우미 추가 (선택)

- [x] HTTP 상태와 본문 status 일치, Content-Type, code, 비어 있지 않은 title과 detail을 공통으로 검증한다. 한글 문구 전체를 고정하지 않는다.

## 완료 확인

```sh
./gradlew :test --tests '*PaymentApiTest'
./gradlew test
```

구현 후 검증한 항목만 체크하고, 변경한 설정의 적용 범위와 테스트 결과, 이월 사항을 문서 하단에 기록한다.

## 반영 결과

2026-12-16 커밋 `b8423de`에서 P1 2건, P2 2건, 선택 항목 P3를 반영했다.

- 회귀 테스트를 먼저 추가하고, 수정 전에 4건이 실패하는 것을 확인했다(숫자 enum, 중복 키, 타입 제한, 조회 ID 형식). 정상 본문 뒤에 `{}`를 붙인 요청은 수정 전에도 400이었으므로 회귀 테스트로 고정했다.
- 거부되는 모든 POST는 공통 도우미 `assertRejected`로 검증한다. 400, `INVALID_REQUEST`, payment 0건, Mock 결제사 `authorizeCalls` 0회를 한 번에 확인한다. 정상 주문과 유효한 헤더를 써서, 다른 검증 오류 때문에 테스트가 통과하는 일을 막았다.

| 항목 | 반영 방식 | 테스트 |
|---|---|---|
| P1 숫자 enum | `spring.jackson.datatype.enum.fail-on-numbers-for-enums: true` | `numericEnumsAreRejected`: channel과 method에 `0`, `1`, `"0"`, `"1"`을 보낸다 |
| P1 중복 키 | `spring.jackson.read.strict-duplicate-detection: true` | `duplicateFieldsAreRejected`: 원문 JSON으로 루트·`legs[]` 키의 같은 값 반복과 다른 값을 모두 보낸다 |
| P2 타입 제한 | `shared/JsonStrictnessConfig`의 `JsonMapperBuilderCustomizer`. 문자열 필드는 숫자·불리언을, 정수 필드는 문자열·불리언을 거부한다(`CoercionAction.Fail`) | `wrongJsonTypesAreRejected`: 문자열·불리언 금액, 숫자·불리언 토큰과 orderRef, 객체 legs를 보낸다 |
| P2 조회 ID | `MethodArgumentTypeMismatchException`을 `handleInvalidRequest`에 추가하고 고정 문구를 쓴다 | `malformedPaymentIdReturns400`: `abc`, `9223372036854775808`을 조회한다. 없는 유효 ID의 404는 유지한다 |
| P3 공통 검증 | `problem(HttpStatus, code)` 도우미. HTTP 상태와 본문 status, `application/problem+json`, code, 비어 있지 않은 title·detail을 확인한다 | 기존 오류 테스트를 모두 이 도우미로 바꿨다. 한글 문구 전체는 고정하지 않는다 |

- **설정 적용 범위**: 세 설정은 Boot가 구성하는 전역 `JsonMapper`, 즉 MVC 요청·응답 변환에 적용된다.
  - 지금 요청 본문은 `PaymentRequest` 하나뿐이다.
  - 강제 변환 제한과 중복 키 검사는 역직렬화에만 작용하므로, 앱이 쓰는 JSON 응답은 바뀌지 않는다.
  - 결제사 어댑터는 정적 `RestClient.builder()`와 자체 `STRICT_JSON` 파서를 쓰므로 영향이 없다.
  - Task 6 1차 수정의 `accept-float-as-int: false`(소수 금액 거부)도 유지된다.
- **범위를 좁힌 재리뷰**: 5건 모두 반영됐고 새 결함은 없었다. 다음 세 가지도 확인했다.
  - 기존 단언이 도우미로 바뀌면서 약해지지 않았다. 토큰·orderRef 비반사, payment 0건 검증이 그대로다.
  - 정상 입력(JSON 정수 금액, 일반 문자열)은 그대로 통과한다.
  - 전역 설정이 다른 JSON 처리에 영향을 주지 않는다.
- **테스트 결과**: `./gradlew test --rerun-tasks` 117/117 통과(루트 107, mock-gateway 10). `PaymentApiTest`는 21개다.

### 남은 사항

- 중복 키 검사는 같은 JSON 객체 안에서만 동작한다. 대소문자만 다른 키(`amount`와 `Amount`)는 Jackson이 다른 키로 본다. Boot 기본 설정에서는 알 수 없는 속성으로 무시된다. 다른 구성 요소가 대소문자를 구분하지 않고 해석할 위험은 API 게이트웨이를 도입할 때 검토한다.
- `legs` 키 자체가 중복된 경우는 별도 테스트가 없다. 설정이 전역이라 같은 방식으로 거부될 것으로 본다. 최종 리뷰에서 테스트 추가 여부를 판단한다.
- Task 6 내부 리뷰에서 이월한 항목:
  - `ORDER_ALREADY_HAS_ACTIVE_PAYMENT`와 `UNSUPPORTED_PAYMENT_METHOD`의 `$.code` 단언이 없다.
  - 415 응답에는 `code` 속성이 없다.
  - `PaymentException` 내부 메시지에 요청 값이 들어 있다. 지금은 응답과 로그 어디에도 노출되지 않는다.

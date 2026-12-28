# Phase 1 Task 4 코드 리뷰 — 결제사 포트와 HTTP 어댑터

2026-12-15 · 검토 범위 `fe92364..4b1fbfd` · 구현 `b04660b` 및 토큰 마스킹 `4b1fbfd`

**Task 5 연결 전에 응답 확정 조건 보완을 권장한다.** [Task 4 계약](../plans/2026-12-14-phase1-payment-core.md#task-4-결제사-포트와-http-어댑터)은 계약 위반과 해석 불가 응답을 Unknown으로 처리한다. 잘못된 Approved는 원장 기록으로 이어지고 잘못된 Declined는 FAILED 후 다른 키로 다시 승인할 수 있게 한다.

## 재현 결과

전체 Gradle 테스트 65개 통과(게이트웨이 12개 포함). 별도로 Java 21에서 프로젝트 테스트 클래스 경로와 MockRestServiceServer를 사용해 아래 응답을 재현했다. 임시 재현 코드는 저장소 테스트 수에 포함되지 않는다. 요청 ID는 r이고 별도 표시가 없으면 HTTP 200, application/json이다.

| 응답 | 관측 결과 |
|---|---|
| `{"requestId":"r","status":"APPROVED","extTxId":123}` | Approved("123") |
| `{"requestId":"r","status":"DECLINED","declineCode":false}` | Declined("false") |
| `{"requestId":"r","status":"APPROVED","status":"DECLINED","declineCode":"X"}` | Declined("X") |
| `{"requestId":"r","status":"DECLINED","extTxId":"A-1","declineCode":"X"}` | Declined("X") |
| `Content-Type: bad`, 본문 `bad-mime` | InvalidMediaTypeException 전파 |
| `not-json` 또는 HTTP 500 | 둘 다 Unknown("COMMUNICATION_ERROR") |

## 수정 및 검증 체크리스트

- [x] **P1 · 응답 필드 타입과 중복 키를 검증한다.** [HttpPaymentGateway.java 50\~57행](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L50)에서 String DTO로 변환한 뒤에는 원래 타입과 중복 키 정보가 사라진다. 게이트웨이 전용 JSON 파서에서 중복 키를 거부하고 필수 필드의 원래 JSON 타입이 문자열인지 확인한다. 위 첫 세 입력은 모두 Unknown이어야 한다. 중복 키 테스트에는 원문 JSON을 사용한다.
- [x] **P1 · 상충하는 승인·거절 근거에 대한 규칙을 명시한다.** [81\~93행](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L81)은 해당 상태의 필수 필드만 검사한다. 현재 명세에 반대편 필드의 처리 규칙은 없다. Mock 계약 보강안으로 DECLINED에 유효한 extTxId가 있거나 APPROVED에 유효한 declineCode가 있으면 Unknown을 권장한다. 반대 필드가 null 또는 누락된 정상 응답은 계속 허용한다.
- [x] **P1 · 잘못된 응답 Content-Type을 Unknown으로 처리한다.** [58\~65행](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L58)에서 InvalidMediaTypeException이 내부 오류로 전파된다. Task 5 흐름에서는 TX2가 생략되어 SENDING이 남는다. 응답 헤더 해석 오류만 좁게 처리하고 미등록 결제사 등 설정 오류는 계속 전파한다.
- [x] **P2 · Unknown 사유를 구분한다.** [55\~61행](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L55)의 retrieve() 기본 처리로 4xx·5xx는 classify에 도달하지 않는다. HTTP 상태 오류, 본문 해석 실패, 전송 오류를 구분한다. 기존 409·500·잘못된 JSON·연결 거부 테스트에서 reason까지 단언한다. 응답 본문과 예외 메시지는 로그에 남기지 않는다.

[HttpPaymentGatewayTest](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java)의 요청 ID 일치, 길이 제한, 비정상 상태 코드, 마스킹 검증은 유지한다. 실제 승인 저장 후 2초 타임아웃 검증은 Task 5에서 진행한다.

```bash
./gradlew :test --tests 'com.paymentlab.gateway.*' --rerun-tasks
./gradlew test --rerun-tasks
```

## 반영 결과

2026-12-15 커밋 `9130d77`에서 위 4건을 반영했다. 응답 확정 계약과 사유 코드 11개는 [결정 문서](../../spec/decisions.md)의 "Task 4 리뷰 반영" 절에 명시했다.

- 회귀 테스트를 먼저 작성해 구현 전 6개 실패를 확인했다. 재현 표의 입력이 각각 `Approved("123")`, 중복 키 확정, 배열 본문 `COMMUNICATION_ERROR`, DECLINED+extTxId 확정, `InvalidMediaTypeException` 전파, 400 `COMMUNICATION_ERROR`로 실패했다.
- 어댑터는 `exchange`로 상태 코드, Content-Type 원문, 본문 문자열을 받아 직접 검증한다. 중복 키와 후행 토큰을 거부하는 전용 Jackson 3 파서를 쓰고, 네 필드는 JSON 문자열일 때만 인정한다.
- 상충 필드 규칙은 리뷰 제안보다 엄격하게 정했다. 반대 필드가 null이 아니면 유효 여부와 관계없이 `CONFLICTING_RESULT_FIELDS`다. null이거나 누락된 정상 응답은 확정한다.
- Content-Type은 `application/json`과 `application/*+json`만 인정한다. 해석 오류만 좁게 Unknown으로 처리하고 미등록 결제사와 내부 버그는 계속 전파한다.
- 모든 Unknown 테스트가 사유까지 단언한다. 4xx·5xx·3xx는 `UNEXPECTED_HTTP_STATUS`, 잘못된 JSON은 `MALFORMED_BODY`, 연결 거부와 실제 소켓 read timeout은 `COMMUNICATION_ERROR`다.
- 범위를 좁힌 재리뷰에서 모두 반영됐고 새 결함은 없었다. `./gradlew test --rerun-tasks` 70/70 통과(게이트웨이 17개).

후속 검토: 헤더 수신 뒤 본문이 멈추면 JDK 클라이언트의 read timeout이 본문 읽기를 끊지 못할 수 있다(이번 수정 전부터 있던 동작). Task 5에서 결제사 호출 전체 시간 상한과 함께 확인한다. 후행 토큰과 빈 문자열 반대 필드 테스트는 최종 리뷰에서 추가 여부를 판단한다.

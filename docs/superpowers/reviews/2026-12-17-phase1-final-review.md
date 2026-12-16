# Phase 1 최종 코드 리뷰 — 결제 코어

2026-12-17 · 검토 기준 `3515c1f` · [Task 7 리뷰](2026-12-16-phase1-task7-review.md) 반영 커밋 `8bab934`

**Phase 1 종료 전 P2 세 건을 구현하고 P3 한 건을 문서에 반영한다.** 이번 검토에서 P1 결함은 발견하지 못했다. 기존 TX1과 TX2 분리, 주문 잠금, 멱등 충돌 재조회, 원장 기록과 상태 변경의 원자성을 유지한다.

## 리뷰 당시 검증 결과

`./gradlew clean build` 성공. 결제 코어 117개와 Mock Gateway 10개가 모두 통과했다. 실패와 건너뜀은 각각 0건이었다. Task 7의 주문별 결제 연결, 승인 전후 최상위 상태와 ID, JSON 파싱, T02 테이블별 행 수 검증도 반영됐다. 로컬 Docker Compose와 curl 수동 검증은 이번 리뷰에서 재실행하지 않았다.

아래 결과는 수정 전 코드 기준이다. 잘못된 설정과 손상된 UTF-8 응답은 코드 검토에서 식별한 위험이며 개별 재현은 아직 하지 않았다. 회귀 테스트를 먼저 작성해 현재 동작과 수정 후 결과를 구분해 기록한다.

## Claude Code 구현 체크리스트

### P2 · 결제사 설정 오류를 기동 시점에 검출

[GatewayConfig](../../../src/main/java/com/paymentlab/gateway/adapter/GatewayConfig.java#L18)는 기본 결제사 등록 여부를 검사한다. [GatewayProperties](../../../src/main/java/com/paymentlab/gateway/adapter/GatewayProperties.java)의 설정값도 검증해 잘못된 설정이 첫 결제에서 드러나는 일을 방지한다.

- [x] 기본 결제사와 등록된 결제사 이름은 공백만으로 구성할 수 없으며 최대 16자로 제한한다. [스키마](../../../src/main/resources/db/migration/V2__payment_core.sql#L53)의 payment_attempt.provider 길이를 기준으로 한다. 설정 생략 시 기본값 A를 유지한다.
- [x] 각 base-url은 호스트가 있는 HTTP 또는 HTTPS 절대 URI여야 한다. 누락, 상대 경로, 다른 스킴, 호스트 누락을 거부한다.
- [x] connect-timeout과 read-timeout은 각각 양수여야 한다. 생략 시 기존 기본값 300ms와 2초를 유지한다.
- [x] [GatewayConfigTest](../../../src/test/java/com/paymentlab/gateway/adapter/GatewayConfigTest.java)의 ApplicationContextRunner로 정상 설정과 16자 이름은 기동 성공, 17자 이름과 잘못된 URL, 각 타임아웃의 0·음수는 기동 실패를 검증한다. 실패 원인에서 문제 설정을 식별할 수 있어야 한다.

### P2 · 중복 결과 로그에서 결제사 응답 값 제거

[PaymentCompletion](../../../src/main/java/com/paymentlab/payment/application/PaymentCompletion.java#L65)의 describe가 외부에서 받은 extTxId와 declineCode를 로그에 기록한다. 응답 값에 개행이나 민감한 문자열이 포함될 수 있다.

- [x] 이미 처리된 Attempt의 결과를 무시하는 분기에서 paymentId, attemptId, 기존 Attempt 상태, 결과 유형만 기록한다. 외부 값과 결과 객체 전체를 출력하지 않는다. 불필요해진 describe를 제거한다.
- [x] [PaymentServiceIntegrationTest](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java)에서 중복 승인과 거절에 서로 다른 식별용 문자열을 넣고 CapturedOutput으로 두 값이 노출되지 않는지 확인한다. 상태와 원장 건수는 그대로 유지돼야 한다.

### P2 · 손상된 UTF-8 결제사 응답을 UNKNOWN으로 처리

[HttpPaymentGateway](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L77)의 String 생성자는 잘못된 바이트를 대체 문자로 바꿀 수 있다. 손상된 extTxId가 정상 문자열 검증을 통과하면 원장 source_ref에 잘못된 거래 식별자가 남을 수 있다.

- [x] [HttpPaymentGatewayTest](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java)에 정상적인 HTTP 200 JSON 응답을 준비한다. 요청 ID는 일치시키고 승인 extTxId 또는 거절 declineCode 문자열 안에 잘못된 UTF-8 바이트를 직접 삽입한다. 정상 문자열로 인코딩한 대체 문자는 이 조건을 재현하지 못한다.
- [x] 응답마다 UTF-8 CharsetDecoder를 생성하고 malformed input과 unmappable character를 CodingErrorAction.REPORT로 처리한다. 디코딩 실패만 좁게 분류하고 응답 본문과 예외 메시지는 로그에서 제외한다.
- [x] 두 손상 사례 모두 GatewayResult.Unknown을 반환하는지 검증한다. 정상 UTF-8 승인·거절과 기존 응답 검증도 유지한다. 새 사유 코드를 도입하면 [설계 결정](../../spec/decisions.md)의 사유 표에 추가한다.

### P3 · TX1 이후 예외 응답의 보장 범위 명시

- [x] [설계 결정](../../spec/decisions.md)의 ‘Phase 1 최종 리뷰 반영’ 중 P-1을 [PaymentService.pay](../../../src/main/java/com/paymentlab/payment/application/PaymentService.java#L45)의 실제 동작에 맞게 수정한다. 이 항목은 문서 변경만 필요하다.

> TX1 커밋 후 결제사 호출 또는 TX2에서 런타임 예외가 발생하면 현재 결제 상태를 재조회한다. 조회에 성공하면 기존 HTTP 상태 코드 정책을 적용한다. 신규 결제가 비최종 상태이면 202, 이미 최종 상태로 커밋됐다면 201을 반환한다. DB 장애 등으로 재조회까지 실패하면 5xx가 발생할 수 있다.

## Phase 2 이월

이번 수정 범위에서는 제외한다. Phase 2 착수 시 결제사 응답 크기 상한과 헤더 수신 후 본문이 멈추는 경우를 포함한 전체 호출 시간 상한을 확인한다. 복구 작업에서는 SENDING lease 만료, UNKNOWN 상태 조회, 거절 확정 근거와 락 순서를 다룬다. V3에서 (status, lease_until) 인덱스 추가와 FK 없는 참조 컬럼을 검토한다.

## 수정 후 완료 확인

```sh
./gradlew :test --tests '*GatewayConfigTest' --tests '*HttpPaymentGatewayTest' --tests '*PaymentServiceIntegrationTest'
./gradlew clean build
```

검증이 끝난 항목만 체크한다. 아래에 수정 전 재현 결과, 변경 내용, 대상 테스트와 전체 빌드 결과, 남은 사항을 기록한다. 리뷰 당시 127건은 비교 기준이며 추가 테스트를 포함한 실제 실행 건수를 기록한다.

## 반영 결과

2026-12-17 커밋 `1355032`에서 P2 3건과 P3 1건을 반영했다. Phase 2 이월 항목은 범위에서 제외했다.

### 수정 전 재현 결과

회귀 테스트를 먼저 작성했고, 수정 전에 8건이 실패했다. 모두 컴파일 실패가 아니라 단언 실패였다.

- **설정 검증 4건**: `invalidBaseUrlsFail`, `nonPositiveTimeoutsFail`, `missingBaseUrlFails`, `seventeenCharProviderNameFails`. 잘못된 설정으로도 앱이 기동됐다.
- **중복 결과 로그 2건**: 중복 승인·거절에 넣은 식별용 문자열이 로그에 남았다.
- **손상 UTF-8 2건**: 승인 extTxId와 거절 declineCode에 잘못된 바이트를 넣은 응답이 각각 Approved와 Declined로 확정됐다.

### 변경 내용

| 항목 | 반영 방식 | 테스트 |
|---|---|---|
| P2 결제사 설정 기동 검증 | `GatewayProperties`와 `Provider.validate`의 생성자에서 검사한다. 이름은 공백 불가, 16자 이하이고 생략하면 A다. base-url은 호스트가 있는 http/https 절대 URI여야 한다. 두 타임아웃은 양수여야 하고 기본값 300ms·2s는 유지한다. 오류 메시지에는 설정 경로만 넣고 URL·이름 값은 넣지 않는다 | `GatewayConfigTest`(ApplicationContextRunner): 기본값과 16자는 기동 성공. 17자 이름(결제사, 기본 결제사), 공백 이름, base-url 누락, 잘못된 URL 6종(상대 경로, ftp, `http://`, `https:///path`, 스킴 없음, file), 각 타임아웃의 `0`·`0s`·`-1s`·`-5ms`는 기동 실패. 실패 원인에 문제 설정 경로가 들어 있는지 확인한다 |
| P2 중복 결과 로그 축소 | `PaymentCompletion`에서 이미 처리된 Attempt의 결과를 무시할 때 paymentId, attemptId, 기존 Attempt 상태, 결과 유형(클래스 단순 이름)만 기록한다. `describe`는 제거했다 | `PaymentServiceIntegrationTest`: 중복 승인(`SENTINEL-EXT-TX-…\nforged`)과 중복 거절(`SENTINEL-DECLINE-…`)의 식별 문자열이 로그에 없는지 확인한다. 결제·Attempt 상태와 원장 건수는 바뀌지 않는다 |
| P2 손상 UTF-8 → UNKNOWN | `HttpPaymentGateway.decodeUtf8`가 응답마다 새 UTF-8 `CharsetDecoder`를 만들고, malformed와 unmappable은 `REPORT`로 처리한다. `CharacterCodingException`만 잡아 `Unknown("INVALID_ENCODING")`으로 분류한다. 로그는 남기지 않는다 | `HttpPaymentGatewayTest`: `ByteArrayOutputStream`으로 원시 바이트 `0xC3 0x28`과 `0xFF`를 승인 extTxId와 거절 declineCode에 직접 넣는다. 둘 다 Unknown이다. 정상 승인·거절과 기존 응답 검증은 유지한다 |
| P3 문서 | `decisions.md`의 "Phase 1 최종 리뷰 반영" P-1 문구를 리뷰 문서의 인용문대로 바꿨다. 재조회 성공 시 기존 상태 코드 정책(비최종 202, 이미 최종 201), 재조회 실패 시 5xx 가능 | 문서 변경 |

- 새 사유 코드 `INVALID_ENCODING`을 [설계 결정](../../spec/decisions.md)의 "Task 4 리뷰 반영" 사유 표에 추가했다.
- 디코딩 예외만 좁게 처리한다. 200이 아니거나 JSON이 아닌 응답은 기존 사유(`UNEXPECTED_HTTP_STATUS`, `INVALID_CONTENT_TYPE`)를 그대로 받는다. 빈 본문은 `EMPTY_BODY`다. 분류가 바뀐 것은 "200 JSON이면서 본문이 잘못된 UTF-8"인 응답뿐이다.
- 지난 최종 리뷰의 M-2에서 늦게 도착한 결과의 extTxId와 declineCode를 로그에 남기기로 했던 결정은 이번 P2에 따라 철회했다.
- 범위를 좁힌 재리뷰에서 4건 모두 반영됐고 새 결함은 없었다. 다음 네 가지도 확인했다.
  - 테스트의 잘못된 바이트가 Java String을 거치지 않고 어댑터에 도달한다.
  - 예외를 잡는 범위가 디코딩 실패로 좁혀져 있다.
  - 기존 테스트 컨텍스트와 local 프로필 설정이 새 검증을 통과한다.
  - 새 로그에 외부 응답 값이 없다.

### 테스트 결과

| 명령 | 결과 |
|---|---|
| `./gradlew :test --tests '*GatewayConfigTest' --tests '*HttpPaymentGatewayTest' --tests '*PaymentServiceIntegrationTest'` | 통과 |
| `./gradlew clean build` (컨트롤러가 `--rerun-tasks`로 재확인) | BUILD SUCCESSFUL, 139/139 (결제 코어 129, Mock Gateway 10), 실패·건너뜀 0 |

리뷰 당시 127건에 새 테스트 12건(설정 8, HTTP 어댑터 2, 통합 2)이 더해졌다.

### 남은 사항

- **Phase 2 이월**(이 문서의 "Phase 2 이월" 절):
  - 결제사 응답 크기 상한과 전체 호출 시간 상한.
  - SENDING lease 만료, UNKNOWN 조회, 거절 확정 근거와 락 순서.
  - V3의 `(status, lease_until)` 인덱스와 FK 없는 참조 컬럼 검토.
- `duplicateDeclinedDoesNotLogExternalValues`는 Mock 결제사가 이미 승인한 결제에 거절 결과를 다시 반영하는 구조다. 그래서 무시 분기는 중복 승인 테스트와 같다. 거절 값이 로그에 나오지 않는다는 요구는 충족한다.
- `blankProviderNameFails`는 수정 전에도 통과했다(기존 검사). 새 검증이 회귀했을 때 잡아 주는 힘은 17자 테스트보다 약하다.
- 손상 UTF-8 테스트는 실제 소켓이 아니라 `MockRestServiceServer`로 응답한다. 어댑터가 응답을 읽는 경로(`readAllBytes`)는 같다.

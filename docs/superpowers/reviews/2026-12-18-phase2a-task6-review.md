# Phase 2a Task 6 코드 리뷰 — 결제사 조회 어댑터와 응답 크기 제한

2026-12-18 · 검토 범위 `fe0bbd2..1fcb66e` · High 0건, Medium 1건, Low 3건

**조건부 통과.** Task 7 전에 M-1을 우선 수정하고 L-1의 실제 소켓 테스트를 함께 보강한다.

## Claude Code 작업 요청

[Task 6 계획](../plans/2026-12-18-phase2a-recovery.md#L328)과 [응답 크기 및 시간 제한 설계](../specs/2026-12-18-phase2a-recovery-design.md#L217)를 기준으로 아래 네 항목을 코드, 테스트, 사유 표에 반영한다. Task 7 작업자 구현과 원 승인 금액 대조는 이번 범위에서 제외한다.

승인과 조회의 공통 파서, 엄격한 UTF-8·중복 키·후행 토큰 검증, 조회 금액의 양의 long 정수 조건, 요청 ID와 상태별 필드 검증을 유지한다. 통신 오류 분류를 위해 일반 RuntimeException까지 삼키거나 응답 본문과 인증 토큰을 로그에 남기지 않는다.

## M-1. 크기 초과 판정 뒤 남은 응답을 읽지 않도록 한다

[HttpPaymentGateway.readRaw](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L133) · [GatewayConfig.restClient](../../../src/main/java/com/paymentlab/gateway/adapter/GatewayConfig.java#L30) · [기존 경계값 테스트](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L393)

`readNBytes(MAX_RESPONSE_BYTES + 1)`은 어댑터의 읽기를 16,385바이트로 제한한다. 그러나 Spring Web 7.1.0 바이트코드에서 RestClient가 exchange 콜백 종료 후 응답을 닫고, `JdkClientHttpResponse.close()`가 본문 스트림을 닫기 전에 `StreamUtils.drain(body)`를 호출하는 것을 확인했다. 남은 본문을 계속 소비하거나 서버가 전송을 멈추면 timeout까지 기다릴 수 있다. 현재 테스트는 16,385바이트에서 본문이 끝나므로 추가 읽기를 감지하지 못한다. 리뷰 당시 실제 소켓 재현은 수행하지 않았다.

- [x] L-1의 소켓 도우미와 운영용 `GatewayConfig.restClient`를 사용해 승인과 조회 각각의 회귀 테스트를 먼저 작성한다. HTTP 200, application/json, 충분히 큰 Content-Length를 보내고 본문 16,385바이트만 전송한다. 서버는 호출이 반환될 때까지 나머지를 보내지 않고 연결을 유지한다.
- [x] read timeout보다 충분히 짧은 제한 시간 안에 승인 `Unknown("RESPONSE_TOO_LARGE")`, 조회 `Failed("RESPONSE_TOO_LARGE")`가 반환되는지 검증한다. 예를 들어 read timeout을 5초로 두고 2초 이내 반환을 확인한다. 종료 시 drain에서 발생한 예외가 무시될 수 있으므로 사유만 확인하면 결함을 놓친다.
- [x] 수정 전 실패 원인을 확인한다. 초과 판정 즉시 콜백 안에서 본문 스트림을 닫는 방식을 우선 검토한다. 실제 JDK 클라이언트에서 후속 drain이 대기하지 않고 리소스가 정리되는지 위 테스트로 확인한다. 선언된 길이만으로 판단하지 않도록 기존 바이트 제한도 유지한다.
- [x] 정확히 16KiB인 유효 응답은 허용하고 16KiB + 1바이트부터 거부하는 기존 테스트를 유지한다.

## L-1. 본문 정지 테스트에서 통신 오류가 발생한 단계를 검증한다

[callAgainstStalledBody 및 bodyStallAfterHeadersIsTimedOut](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L409)

서버가 헤더를 보내기 전에 실패하거나 연결 단계에서 timeout이 발생해도 같은 COMMUNICATION_ERROR가 반환된다. 서버 예외를 모두 무시하고 300ms 설정에 5초까지 허용하는 현재 검증은 이 경우에도 통과할 수 있다.

- [x] 응답 헤더와 본문 일부를 flush한 직후 서버가 신호를 보내도록 한다. 호출 종료 전에 전송이 완료됐는지 확인한다. 서버의 flush만으로 클라이언트 수신까지 증명할 수 없으므로 가능하면 테스트용 응답 스트림에서 첫 바이트를 읽었는지도 기록한다.
- [x] 서버 스레드의 예기치 않은 오류를 테스트 스레드에 전달한다. 의도한 종료로 발생한 예외만 구분해 처리하고 finally에서 소켓과 스레드를 정리한다. 모든 대기에 상한을 둔다.
- [x] 승인·조회 모두 상한 미만의 부분 본문에서 멈췄을 때 COMMUNICATION_ERROR가 반환되는지 확인한다. 설정한 read timeout에 CI 지연 여유를 더해 경과 시간을 검증하고, M-1의 조기 반환 사례와 구분한다.

## L-2. 복합 오류의 사유 우선순위를 명시한다

[parseEnvelope](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L166) · [사유 표](../../spec/decisions.md#L106)

현재 검증 순서는 HTTP 상태 → Content-Type → 크기다. 20KiB인 HTTP 500 응답은 UNEXPECTED_HTTP_STATUS, 같은 크기의 HTTP 200 text/plain 응답은 INVALID_CONTENT_TYPE으로 분류된다.

- [x] 계획의 크기 초과 규칙에 맞춰 상한 초과를 확인한 경우 RESPONSE_TOO_LARGE를 우선하는 방안을 권장한다. 기존 순서를 유지한다면 근거와 우선순위를 사유 표에 명시한다.
- [x] 위 두 복합 오류에 대해 승인과 조회의 반환 타입과 사유를 각각 검증한다. 상한 이내의 기존 HTTP 상태 및 Content-Type 오류 분류는 유지한다.

## L-3. 승인 검증 메서드의 주석을 구현과 일치시킨다

[approvedViolation](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L205)

- [x] 호출 전에 충돌을 확인한다는 설명을 삭제한다. 메서드 내부에서 declineCode 충돌과 extTxId 유효성을 검사하고 위반이 없으면 null을 반환한다고 적는다.

## 검증 및 완료 보고

리뷰 시점에 아래 첫 명령으로 어댑터 테스트 29개가 모두 통과했다. 전체 테스트는 당시 실행하지 않았다.

```bash
./gradlew --offline :test --tests '*HttpPaymentGatewayTest' --rerun-tasks
./gradlew --offline test --rerun-tasks
```

수정 후 두 명령을 실행한다. 항목별 변경 내용과 미반영 사유, M-1의 수정 전후 승인·조회 반환 시간과 사유, L-2에서 선택한 우선순위, 실제 테스트 결과를 보고한다. 실행하지 못한 검증은 원인과 함께 구분해 기록한다.

## 반영 결과

2026-12-18 · 반영 커밋 `90a5071`(구현자), 후속 커밋(컨트롤러: close 예외 처리와 이 기록) · 네 항목 모두 반영, 미반영 없음

### 독립 검토

- **M-1 사실 확인.** spring-web 7.1.0 `JdkClientHttpResponse.close()` 바이트코드는 `StreamUtils.drain(body)` → `body.close()` 순서이고, `IOException`은 삼킨다. `readRaw`는 HTTP 상태와 무관하게 본문을 먼저 `readNBytes(16KiB+1)`로 읽은 뒤 스트림을 연 채로 콜백을 끝냈다. 그래서 크기 초과로 판정해도, 이어지는 close가 남은 본문을 끝까지 읽거나 서버가 멈추면 read timeout까지 기다렸다. 사유는 그대로 `RESPONSE_TOO_LARGE`라서 기존 테스트로는 드러나지 않았다.

### 항목별 반영

| 항목 | 반영 내용 |
|---|---|
| M-1 | 초과로 판정하면 exchange 콜백 안에서 본문 스트림을 즉시 닫는다. 뒤이은 drain은 닫힌 스트림에서 바로 끝난다. 바이트 상한(16KiB+1까지 읽기)은 유지하고, `Content-Length`로 판단하지 않는다. 닫다가 `IOException`이 나도 무시해서 사유가 `COMMUNICATION_ERROR`로 바뀌지 않게 했다(재리뷰 Minor 반영). 회귀 테스트 `oversizedBodyWithStalledRemainderReturnsPromptly`: 운영용 `GatewayConfig.restClient`, read timeout 5초, `Content-Length` 10,000,000, 본문 16,385바이트 후 정지. 승인 `Unknown`과 조회 `Failed` 모두 사유 `RESPONSE_TOO_LARGE`, 2초 이내 반환, flush 완료 후 반환을 단언한다. 정확히 16KiB 허용, 16KiB+1 거부 테스트는 유지 |
| L-1 | 공용 실제 소켓 도우미 `callAgainstRawServer`로 바꿨다. 서버는 응답 바이트를 flush한 뒤 래치로 알리고, 호출이 반환되기 전에 flush가 끝났는지 단언한다. 서버 스레드의 예기치 않은 예외는 테스트 스레드로 전달하고, 의도한 종료만 구분한다. 모든 대기에 상한을 두고(호출 15초, 서버 10초, join 5초), finally에서 소켓을 닫고 스레드를 회수한다. 정지 테스트는 read timeout 500ms에 경과 시간 400ms 이상 3000ms 이하를 승인과 조회 모두에 대해 검증한다. 하한은 연결 단계의 즉시 실패와, 상한은 조기 반환 사례와 구분하기 위한 것이다. 클라이언트가 첫 바이트를 수신했는지 기록하는 것은 생략했다. 대신 flush 래치와 경과 시간 하한을 증거로 삼는다 |
| L-2 | 권장안을 채택해 `RESPONSE_TOO_LARGE`를 최우선 사유로 정했다. 본문을 상태 판정 전에 이미 읽으므로 실제 코드 순서와도 맞다. 우선순위: `RESPONSE_TOO_LARGE` → `UNEXPECTED_HTTP_STATUS` → `INVALID_CONTENT_TYPE` → `INVALID_ENCODING` → `EMPTY_BODY` → `MALFORMED_BODY` → 필드 타입·requestId·status별 검증. 이 순서와 즉시 닫기를 `docs/spec/decisions.md` 사유 표에 적었다. 20KiB 본문의 HTTP 500 응답과 HTTP 200 text/plain 응답이 승인과 조회 모두에서 `RESPONSE_TOO_LARGE`인지 테스트한다. 상한 이하의 기존 분류 테스트는 바꾸지 않고 통과한다 |
| L-3 | `approvedViolation` 주석을 구현과 일치시켰다: declineCode 충돌과 extTxId 유효성을 메서드 안에서 직접 확인하고, 위반이 없으면 null을 반환한다 |

함께 반영한 Task 6 내부 리뷰 Minor: 예상 밖 `IllegalStateException`이 승인과 조회 양쪽에서 그대로 전파되는지 테스트한다. 정지 테스트에 쓰인 완전한 클래스 이름을 import로 바꾸고 import 순서를 정리했다.

### 검증 결과

| 확인 | 결과 |
|---|---|
| M-1 수정 전 실패 | 구현자의 최초 RED: 승인 경과 5006ms(조회는 앞선 단언 실패로 실행되지 않음). 컨트롤러 재현: `body.close()` 한 줄만 제거하자 32개 중 `oversizedBodyWithStalledRemainderReturnsPromptly`만 실패, 승인 경과 **5004ms** > 2000ms |
| M-1 수정 후 | 같은 테스트가 승인·조회 합계 **0.018초**에 통과하고 둘 다 `RESPONSE_TOO_LARGE`. 수정 후 drain은 예외 없이 즉시 끝났다 |
| 본문 정지 | read timeout 500ms에서 승인·조회 합계 1.018초(호출당 약 0.5초), 둘 다 `COMMUNICATION_ERROR` |
| `./gradlew --offline :test --tests '*HttpPaymentGatewayTest' --rerun-tasks` | 32/32 통과 |
| `./gradlew --offline test --rerun-tasks` | **254/254 통과** (앱 201, Mock 53), 실패·건너뜀 0 |
| `git diff --check` | 깨끗함 |
| 범위로 한정한 재리뷰 | 네 항목 모두 해결, 새 Critical·Important 없음 |

### 남은 사항

- `flushedBeforeReturn`은 서버가 flush했다는 것까지만 증명하고, 클라이언트 수신은 증명하지 못한다. 경과 시간 하한과 크기 초과 사유가 간접 증거다.
- L-2의 20KiB 우선순위 테스트는 MockRestServiceServer 기반이다. 즉시 닫기 경로는 M-1 실제 소켓 테스트(HTTP 200 JSON)로 검증한다.
- finally 안의 서버 오류 단언이 실패하면 원래 예외를 가릴 수 있다. 진단성 문제이고 정확성에는 영향이 없다.

# Phase 2a Task 2 코드 리뷰 — Mock 승인 조회 API

2026-12-18 · 검토 커밋 `0861ccb` · High 0건, Medium 2건, Low 3건

## Claude Code 작업 요청

[구현 계획 Task 2](../plans/2026-12-18-phase2a-recovery.md#L130)와 [설계 §5.1](../specs/2026-12-18-phase2a-recovery-design.md#L71)을 현재 코드와 대조한다. 아래 지적을 검토하고 타당한 항목을 **Mock 조회 API, 테스트, 관련 계약 문서에 반영**한다. Task 3의 앱 테스트 시계 동기화는 이번 범위에서 제외한다. 완료 후 항목별 변경 내용, 미반영 사유, 실제 실행한 검증 결과를 보고한다.

핵심 정합성 결함은 발견하지 못했다. [AuthorizationStore.inquire](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L100)의 기존 행 우선 조회, 단일 시각 사용, 중복 키 발생 후 커밋된 행 재조회, NOT_FOUND_FINAL 응답의 금액 제거를 유지한다. 승인과 조회를 INSERT 직전에 멈춰 두 커밋 순서를 재현하는 기존 테스트도 보존한다.

## M-1. ISO-8601 이외의 requestedAt 입력으로 미처리 기록이 생길 수 있다

[InquiryController.java L22–28](../../../mock-gateway/src/main/java/com/mockpg/InquiryController.java#L22) · [입력 검증 테스트](../../../mock-gateway/src/test/java/com/mockpg/InquiryControllerTest.java#L256)

현재 컨트롤러는 `@RequestParam Instant requestedAt`으로 변환을 위임한다. 로컬 Spring Framework 7.1.0의 InstantFormatter는 숫자를 Epoch 밀리초로 해석하고 RFC 1123 형식도 허용한다. 실제 MVC 경로에서 해당 입력이 통과하는지는 먼저 테스트로 확인한다.

예를 들어 기록이 없는 requestId로 `requestedAt=0`이 통과하면 1970년 시각으로 해석된다. 기한이 지났다고 판정해 NOT_PROCESSED 행을 저장하면 이후 정상 승인도 410으로 차단된다.

- 고정 시계를 사용해 숫자 0, 밀리초 숫자열, 유효한 RFC 1123 날짜, 빈 문자열, 누락, 잘못된 날짜를 각각 검증한다.
- 계약 밖 입력이 통과하면 문자열로 받아 Instant.parse로 명시적으로 파싱하고 변환 실패 시 저장소 호출 전에 400을 반환한다. 기존 requestId 검증을 유지한다.
- 각 거부 사례에서 HTTP 400, DB 행 0건, inquireCalls 0회를 확인한다. 정상 UTC 입력과 마이크로초 단위 경계는 계속 통과해야 한다.

## M-2. HEAD 요청의 상태 변경을 막고 조회 응답의 캐시 정책을 명시한다

[InquiryController.java L22](../../../mock-gateway/src/main/java/com/mockpg/InquiryController.java#L22) · [기한 경과 후 INSERT](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L104)

Spring MVC는 GET 매핑으로 HEAD 요청도 처리할 수 있다. 현재 GET은 기한이 지나고 기록이 없으면 미처리를 확정하는 행을 저장한다. HEAD가 같은 로직에 진입하면 본문을 받지 않는 호출로도 이후 승인이 차단될 수 있다.

- 기록이 없고 기한이 지난 requestId로 HEAD를 보내 현재 동작을 확인한다. 명시적인 HEAD 매핑 등으로 405를 반환하고 Allow에 GET을 포함한다. DB 행 0건과 inquireCalls 0회를 검증한다.
- 정상 GET 응답에 `Cache-Control: no-store`를 적용한다. NOT_FOUND 이후 승인이 저장된 경우 다음 조회에서 최신 APPROVED를 확인할 수 있어야 한다.
- 설계 §5.1에 GET이 기한 경과 시 미처리 기록을 생성하는 조건과 HEAD 및 캐시 정책을 명시한다. 이번 범위에서는 기존 GET 경로를 유지한다. HEAD 차단과 캐시 제어를 적용해도 GET 자체의 영속적인 상태 변경은 남는다.

## L-1. 경합 테스트의 JSON 필드를 정확히 비교한다

[InquiryControllerTest.runRace L212–227](../../../mock-gateway/src/test/java/com/mockpg/InquiryControllerTest.java#L212)

`contains("\"amount\":3000")`은 30000도 통과시킨다. 숫자 패턴이 없다는 검사도 문자열이나 음수 금액을 놓칠 수 있다. 두 분기 모두 기존 MockMvc의 `jsonPath(...).match(mvcResult)`로 필드를 검증한다.

| 먼저 커밋된 행 | 승인 응답 | 조회 응답 |
|---|---|---|
| APPROVED | 200, APPROVED, DB와 동일한 extTxId | 200, APPROVED, 동일한 extTxId, 숫자 금액 3000, declineCode 없음 또는 null |
| NOT_PROCESSED | 410, AUTHORIZATION_WINDOW_EXPIRED | 200, NOT_FOUND_FINAL, amount·extTxId·declineCode 없음 또는 null |

조회 응답의 requestId와 최종 DB 행 1건 및 상태도 확인한다. 기존 동기화 순서와 제한 시간은 유지한다.

## L-2. 반복 조회가 기존 판정을 보존하는지 검증한다

[InquiryControllerTest.java](../../../mock-gateway/src/test/java/com/mockpg/InquiryControllerTest.java)에 다음 사례를 추가한다. 각 사례에서 동일한 requestId와 최초 requestedAt을 유지한다.

- `repeatedNotFoundFinalInquiriesKeepSingleTombstone` — 기한 경과 후 두 번 조회하고 시계를 기한 이전으로 되돌려 다시 조회한다. 세 번 모두 NOT_FOUND_FINAL이고 동일한 NOT_PROCESSED 행 1건만 남아야 한다. 이후 승인 요청도 410이어야 한다.
- `approvedInquiryAfterWindowReturnsOriginalApproval` — 기한 내 승인 후 기한을 넘겨 조회해도 최초 extTxId와 금액을 그대로 반환한다.
- `declinedInquiryAfterWindowReturnsOriginalDecline` — 기한 내 거절 후 기한을 넘겨 조회해도 최초 declineCode와 금액을 그대로 반환한다.

## L-3. 두 조회가 동시에 미처리를 확정하는 경로를 검증한다

[기존 StoreHooks 동기화 예시](../../../mock-gateway/src/test/java/com/mockpg/InquiryControllerTest.java#L169)를 활용해 `concurrentExpiredInquiriesCreateSingleTombstone`을 추가한다.

1. 동일한 requestId의 기록이 없는 상태에서 시계를 기한보다 1μs 뒤로 고정한다.
2. 조회 두 건이 모두 행 없음 판정을 마치고 NOT_PROCESSED INSERT 직전에 도달하도록 한다. 두 호출이 같은 훅을 사용하므로 도착 래치의 초기 카운트는 2로 둔다.
3. 두 호출을 재개하고 두 응답 모두 200과 NOT_FOUND_FINAL인지 검증한다.
4. DB에는 amount가 NULL인 NOT_PROCESSED 행이 정확히 1건이고 inquireCalls는 2, authorizeCalls는 0이어야 한다.

모든 대기에 제한 시간을 두고 실패하더라도 finally에서 대기 중인 스레드를 해제하고 실행기를 종료한다.

## 완료 검증

- [x] 조회 집중 테스트를 `./gradlew :mock-gateway:test --tests '*InquiryControllerTest' --rerun-tasks`로 실행한다.
- [x] `./gradlew :mock-gateway:test`로 기존 승인·관리 API를 포함한 Mock 전체 회귀를 확인한다.
- [x] `git diff --check`를 실행하고 M-1부터 L-3까지 반영 여부와 실제 테스트 결과를 보고한다.

리뷰 당시 저장된 Gradle XML 기준으로 Mock 테스트 35건 중 조회 테스트는 11건이며 모두 통과했다. 리뷰 중 테스트를 재실행하지 않았으므로 이 수치는 수정 전 참고용이다.

## 반영 결과

2026-12-18 커밋 `426eac0`에서 M-1, M-2, L-1, L-2, L-3을 모두 반영했다. 미반영 항목은 없다. 다음 동작은 바꾸지 않았다.
- 기존 행 우선 조회
- 단일 `now`
- 중복 키 발생 후 커밋된 행 재조회
- NOT_FOUND_FINAL 응답의 금액 제거
- 기존 경합 테스트의 동기화 순서와 제한 시간

### 수정 전 재현

회귀 테스트를 먼저 추가했고, 수정 전에 29건 중 7건이 실패했다.
- **비-ISO 입력이 통과함 (리뷰 우려가 실제였음)**: 수정 전 실제 MVC 경로에서 다음 입력이 받아들여졌다.
  - 조회 쿼리: `requestedAt=0`, `1766000000000`, RFC 1123
  - 승인 본문: 숫자 `0`, `1766000000000`
  - 이 값들은 1970년 등 과거 시각으로 해석된다. 그러면 기한 밖으로 판정돼 `NOT_PROCESSED`가 기록되고, 같은 requestId의 정상 승인이 영구히 410이 될 수 있었다.
- **이미 400이던 입력**: 조회의 빈 문자열·잘못된 날짜, 승인의 RFC 1123 문자열·빈 문자열·잘못된 날짜는 수정 전에도 400이었다.
- **HTTP 의미론**: HEAD가 405가 아니었고, GET 응답에 `Cache-Control`이 없었다.

### 항목별 반영

| 항목 | 반영 |
|---|---|
| M-1 requestedAt 엄격 해석 | 공용 헬퍼 `RequestedAtParser`를 만들었다. 문자열을 `Instant.parse`로만 해석하고, 실패하면 저장소 호출과 카운터 증가 **전에** 400을 반환한다. 조회는 `@RequestParam String`으로 받는다. 거부 사례(숫자 0, 밀리초 숫자열, RFC 1123, 빈 문자열, 누락, 잘못된 날짜)마다 400, 행 0, inquireCalls 0, authorizeCalls 0을 확인한다. 정상 UTC 입력과 마이크로초 경계는 통과한다 |
| M-1 확장: 승인 본문 | 리뷰 범위 밖이지만 같은 결함이라 함께 고쳤다. Jackson 기본 `Instant` 역직렬화는 숫자 epoch를 받아들인다. `POST /v1/authorizations`의 `requestedAt`도 문자열로 받아 같은 헬퍼로 해석한다. 숫자, RFC 1123, 빈 문자열, 잘못된 날짜는 400, 행 0, authorizeCalls 0이다. 유효한 ISO 입력은 같은 `Instant`가 되므로 저장되는 `requested_at` 값은 바뀌지 않는다 |
| M-2 HEAD·캐시 | HEAD를 명시적으로 매핑해 405와 `Allow: GET`을 반환한다. 저장소를 호출하지 않으므로 행 0, inquireCalls 0이다. GET 응답에는 `Cache-Control: no-store`를 붙였다. 설계 §5.1에 세 가지를 명시했다: 기록이 없고 기한이 지나면 GET이 `NOT_PROCESSED`를 기록하는 상태 변경 조회라는 점, HEAD 405, no-store와 ISO 문자열 입력 규칙 |
| L-1 경합 테스트 | `runRace`가 `jsonPath`로 requestId, status, extTxId, 숫자 `amount` 3000, 없어야 할 필드의 부재(또는 null), 410 `code`를 비교한다. DB 행 1건과 상태도 확인한다. 동기화 순서와 제한 시간은 그대로다 |
| L-2 반복 조회 | `repeatedNotFoundFinalInquiriesKeepSingleTombstone`: 기한 뒤 두 번 조회하고, 시계를 기한 이전으로 되돌려 다시 조회해도 NOT_FOUND_FINAL이며 행은 1건이다. 이후 승인은 410이다. `approvedInquiryAfterWindowReturnsOriginalApproval`과 `declinedInquiryAfterWindowReturnsOriginalDecline`은 기한 뒤에도 원래 결과를 그대로 돌려주는지 확인한다 |
| L-3 동시 만료 조회 | `concurrentExpiredInquiriesCreateSingleTombstone`: 두 조회가 모두 INSERT 직전에 도달한 뒤 재개한다. 둘 다 200 NOT_FOUND_FINAL이고, 금액 NULL인 NOT_PROCESSED 행 1건, inquireCalls 2, authorizeCalls 0이다. 모든 대기에 제한 시간을 두고 finally에서 해제·종료한다 |

### 검증

| 확인 | 결과 |
|---|---|
| `./gradlew :mock-gateway:test --tests '*InquiryControllerTest' --rerun-tasks` | 통과 |
| `./gradlew :mock-gateway:test --rerun-tasks` | 53/53 통과 |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 182/182 (앱 129, mock-gateway 53), 실패·건너뜀 0 |
| `git diff --check` | 출력 없음 |

- 앱 호환성: 앱 어댑터는 Task 1부터 `requestedAt`을 ISO-8601 UTC 문자열로 보낸다(`HttpPaymentGatewayTest`가 본문을 단언한다). 엄격 해석을 적용한 뒤에도 앱 통합 테스트 129건이 모두 통과했다.
- 범위를 좁힌 재리뷰에서 모두 반영됐고 새 결함은 없었다.

### 남은 사항

- `Instant.parse`는 `+09:00` 같은 오프셋 표기도 받아들인다. 같은 시각으로 정규화돼 UTC로 저장되므로 기한 판정은 달라지지 않는다. 계약 문구는 UTC `Z` 기준으로 유지한다.
- "NOT_FOUND 조회 뒤 승인이 저장되면 다음 조회에서 APPROVED가 보인다"를 직접 검증하는 전용 테스트는 없다. `no-store` 헤더와 `approvalRowWinsRace`가 같은 동작을 덮는다.
- 승인 본문의 JSON 숫자가 String 필드로 들어오는 것은 Jackson의 기본 강제 변환이다. 이를 거부하는 동작은 이번 테스트가 고정한다.

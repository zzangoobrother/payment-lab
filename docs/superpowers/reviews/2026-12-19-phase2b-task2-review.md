# Phase 2b Task 2 코드 리뷰 — Mock 취소 조회 API

2026-12-19 · High 0건, Medium 1건, Low 2건 · Task 3 착수 전 M-1 보완 권장

## Claude Code 작업 요청

`5d32e09`, `11a1bd0`, `3b6db3e`의 변경분을 [구현 계획 Task 2](../plans/2026-12-19-phase2b-cancel.md#L131), [설계 §5.1](../specs/2026-12-19-phase2b-cancel-design.md#L81)과 대조한다. 아래 지적을 검토하고 타당한 항목을 **Task 2 코드와 테스트에 반영**한다. Task 3 작업자 리팩터링은 범위에서 제외한다. 완료 후 항목별 수정 내용, 미반영 사유, 실제 실행한 검증과 남은 제약을 보고한다.

기한 전 미기록 조회의 무변경 원칙, 기한 후 원거래 잠금과 동일 ID 재조회, 충돌 우선 판정, HOLD의 PENDING 유지, 비확정 응답 필드 규칙을 보존한다. HEAD 405와 성공 응답의 Cache-Control: no-store도 유지한다.

## Medium

### M-1. 중복 쿼리 파라미터로 잘못된 미처리 기록이 생성될 수 있다

[CancellationInquiryController.java L29–40](../../../mock-gateway/src/main/java/com/mockpg/CancellationInquiryController.java#L29) · [CancellationStore.java L125–154](../../../mock-gateway/src/main/java/com/mockpg/CancellationStore.java#L125)

실제 컨트롤러와 MockMvc에 저장소 대역을 연결해 확인한 결과, Spring MVC가 반복된 originalExtTxId를 하나의 문자열로 합쳤다. 현재 validId는 공백과 길이만 검사하므로 아래 두 요청은 모두 저장소에 도달했다.

| 쿼리 일부 | 저장소에 전달된 값 | 대역 사용 시 HTTP 응답 |
|---|---|---|
| `originalExtTxId=A&originalExtTxId=B` | `A,B` | 200 |
| `originalExtTxId=A&originalExtTxId=A` | `A,A` | 200 |

기한이 지난 새 요청 ID를 조회할 때 원거래 A가 이미 취소됐더라도 저장소가 A,B로 검색하면 기존 취소를 놓칠 수 있다. 이때 잘못된 원거래 ID로 NOT_PROCESSED 행이 생기면 이후 정상적인 A 조회도 원거래 불일치로 400을 받는다. 이 DB 부작용은 코드 분석 결과이며 실제 DB에서 재현한 범위는 아니다.

**수정 권고**

- 원본 요청에서 requestedAt과 originalExtTxId가 각각 정확히 한 번 전달됐는지 검사한다. 예를 들어 HttpServletRequest.getParameterValues 또는 @RequestParam MultiValueMap을 사용한다.
- 값이 같아도 반복되면 저장소 호출 전에 400을 반환한다. 문자열로 합쳐진 뒤 쉼표로 분리하면 원래 값과 반복 입력을 구별하기 어렵다.
- 기존 누락·빈 값·길이·시각 형식 검증도 유지한다.

**검증** — 기한을 넘긴 상태에서 서로 다른 원거래 ID 반복, 같은 ID 반복, requestedAt 반복을 각각 MockMvc로 요청한다. 짧은 ID를 써서 결합된 값도 64자 이하가 되도록 한다. 모두 400이고 cancelInquireCalls와 해당 요청 ID의 행 수가 증가하지 않아야 한다. 이어서 같은 요청 ID로 정상 조회했을 때 이미 취소된 원거래라면 CONFLICT가 반환되고 CONFLICTED 행만 남아야 한다.

## Low

### L-1. 동일 요청 ID 경합 테스트가 실제 잠금 대기를 확인하지 않는다

[CancellationInquiryControllerTest.java L358–397](../../../mock-gateway/src/test/java/com/mockpg/CancellationInquiryControllerTest.java#L358) · [기존 잠금 대기 확인 도우미](../../../mock-gateway/src/test/java/com/mockpg/CancellationInquiryControllerTest.java#L285)

sameIdCancelAndInquiryRaceIsConsistent의 Thread.sleep(300)과 q.isDone()만으로는 조회가 원거래 잠금을 기다리는지 알기 어렵다. 또한 조회의 requestedAt을 1초 앞당겨 동일 Attempt의 요청 시각이 달라진다.

**수정 및 검증 순서**

1. Mock 시계를 requestedAt + window로 맞추고 POST를 시작한다.
2. POST가 원거래 잠금을 획득하면 훅으로 멈춘다. POST는 이미 판정 시각을 읽었다.
3. Mock 시계를 1μs 전진시키고 POST와 같은 요청 ID, 원거래 ID, requestedAt으로 GET을 시작한다.
4. 기존 awaitInnodbLockWait()로 조회의 실제 잠금 대기를 확인한 뒤 POST를 진행시킨다.
5. 두 응답 모두 200 CANCELED이고 같은 cancelExtTxId를 반환하며 판정 행이 하나인지 검증한다.

두 경합 테스트 모두 대기 시간에 상한을 두고 실패 시에도 finally에서 대기를 해제한다.

### L-2. 같은 요청 ID에서 조회가 먼저 잠금을 획득하는 경합도 검증한다

[CancellationStore.java L168–181](../../../mock-gateway/src/main/java/com/mockpg/CancellationStore.java#L168) · [CancellationInquiryControllerTest.java](../../../mock-gateway/src/test/java/com/mockpg/CancellationInquiryControllerTest.java)

기존 순차 재생 테스트와 POST 선점 테스트만으로는 기한 안에 시작한 POST가 잠금 대기 후 먼저 저장된 미처리 판정을 재사용하는지 확인하기 어렵다. 현재 구현의 잠금 후 재조회에 대한 회귀 테스트를 추가한다.

**추가 테스트 예시** — `inquiryWinsRaceAgainstDelayedCancel`

1. 기한 안에 POST를 시작하고 beforeOriginalLock에서 첫 호출만 멈춘다.
2. 기한 직후로 시계를 옮기고 동일한 requestedAt과 ID로 GET을 시작한다. GET이 원거래 잠금을 획득한 뒤 커밋 전에 멈춘다.
3. POST를 재개하고 awaitInnodbLockWait()로 POST의 잠금 대기를 확인한다. 두 요청은 ID가 같으므로 훅이 양쪽을 함께 멈추지 않도록 호출 순서나 실행 스레드를 구분한다.
4. GET을 진행시켜 NOT_PROCESSED를 커밋한다. POST는 잠금 획득 후 이 행을 재조회해야 한다.
5. GET은 200 NOT_FOUND_FINAL, POST는 410 CANCELLATION_WINDOW_EXPIRED이며 NOT_PROCESSED 행 1건, 성공 취소 0건인지 확인한다.

## 검증 기록과 수정 후 확인

리뷰 시점에 아래 두 번째 명령으로 Mock 전체 90건이 통과했다. 이 중 CancellationInquiryControllerTest는 13건이다. 앱 모듈 전체 회귀 테스트는 실행하지 않았다.

수정 후에는 취소 조회 테스트를 먼저 실행하고 Mock 전체를 재실행한다. 두 경합 테스트는 반복 실행해 대기 시간 초과나 간헐적 실패 여부를 보고한다.

```sh
./gradlew --offline :mock-gateway:test --tests '*CancellationInquiryControllerTest' --rerun-tasks
./gradlew --offline :mock-gateway:test --rerun-tasks
git diff --check
```

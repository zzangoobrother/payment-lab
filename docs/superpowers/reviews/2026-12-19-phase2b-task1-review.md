# Phase 2b Task 1 코드 리뷰 — Mock 카드 전액 취소 요청과 장애 주입

2026-12-19 · High 0건, Medium 2건, Low 2건 · Task 2 착수 전 Medium 보완 권장

## Claude Code 작업 요청

`be474ad`와 `2dc2a38`의 변경분을 [구현 계획 Task 1](../plans/2026-12-19-phase2b-cancel.md#L74), [설계 §5.1](../specs/2026-12-19-phase2b-cancel-design.md#L81)과 대조한다. 아래 지적을 검토하고 타당한 항목을 **Task 1 코드와 테스트에 반영**한다. Task 2 취소 조회 API는 범위에서 제외한다. 완료 후 ID별 수정 내용, 미반영 사유, 실제 실행한 테스트 결과와 남은 제약을 보고한다.

원거래 잠금과 성공 취소 유일 제약, 승인·취소 ID의 이진 비교, 잠근 승인 행의 ext_tx_id 사용, 충돌 우선 판정, 금액이 NULL인 조회 생성 행의 재생 규칙, 커밋 후 응답 지연을 유지한다. M-2는 구현 계획의 예약 소비 순서 자체를 재검토하는 항목이다.

## Medium

### M-1. JSON 금액이 정수로 변환된 뒤 검사되어 잘못된 요청이 통과할 수 있다

[CancellationController.java L17–35](../../../mock-gateway/src/main/java/com/mockpg/CancellationController.java#L17)

CancellationRequest가 amount를 long으로 받으므로 컨트롤러의 양수 검사가 실행될 때는 원래 JSON 타입이 사라진다. 프로젝트의 Jackson 3.1.8 기본 JsonMapper와 실제 요청 클래스로 다음 변환을 확인했다. 이 실험은 DTO 역직렬화 단계까지 수행했다. HTTP 경로는 아래 회귀 테스트로 확인한다.

| JSON 입력 | 변환된 amount |
|---|---:|
| `{"amount":1000.9}` | 1000 |
| `{"amount":"1000"}` | 1000 |
| `{"amount":1000,"amount":999}` | 999 |

승인액이 1000원이면 1000.9가 잘려 전액 취소로 받아들여질 수 있다. 취소 요청에서 양의 JSON 정수만 허용하고 long 범위를 검사한다. 중복 키는 값이 덮어써지기 전에 검출한다. 기존 승인 API의 역직렬화 동작은 유지한다.

**검증** — MockMvc에 원시 JSON을 전송한다. 소수, 숫자 문자열, boolean, long 범위 초과, 중복 amount 키를 각각 400으로 거부하고 취소 행이 생기지 않는지 확인한다. 잘못된 값이 변환되면 승인액과 일치하는 입력을 포함한다. 정상 정수 요청은 기존대로 성공해야 한다.

### M-2. 같은 요청 ID의 동시 호출에서 장애 예약이 사라질 수 있다

[CancellationStore.java L111–126](../../../mock-gateway/src/main/java/com/mockpg/CancellationStore.java#L111) · [기존 재생 테스트](../../../mock-gateway/src/test/java/com/mockpg/CancellationControllerTest.java#L356)

1. 같은 원거래에 REJECT를 예약한다. 요청 A가 기존 행이 없음을 확인하고 예약을 꺼낸 직후 멈춘다.
2. 같은 cancelRequestId의 B가 예약 없이 원거래 잠금을 먼저 획득해 CANCELED를 커밋한다.
3. A가 잠금을 얻고 B의 판정을 재생한다. 두 응답은 일치하지만 예약한 거절은 한 번도 적용되지 않는다.

기존 테스트는 이미 커밋된 행의 재생만 확인한다. 위 경합은 코드 검토로 식별했으며 아직 재현 테스트를 실행하지 않았다.

**수정 권고** — 기존 행 조회 → 원거래 잠금 → 동일 요청 ID 재조회 → 신규 판정에만 예약 소비 → 판정 저장 순으로 변경한다. DROP_BEFORE_SAVE는 잠금 뒤 저장 전에 반환한다. 기존 행 재생은 다음 신규 요청의 예약을 소비하지 않아야 한다.

**검증** — 동일 ID의 두 요청을 동기화 훅으로 겹치게 한다. REJECT에서는 둘 다 같은 REJECTED 판정, HOLD에서는 둘 다 202와 같은 PENDING 행을 확인한다. 두 경우 모두 행은 하나여야 한다. 별도 신규 ID로 예약이 한 번만 소비됐는지도 확인한다.

## Low

### L-1. 500ms 대기만으로 두 번째 요청의 잠금 대기를 확인하기 어렵다

[CancellationControllerTest.java L266–289](../../../mock-gateway/src/test/java/com/mockpg/CancellationControllerTest.java#L266)

Thread.sleep(500) 뒤 second.isDone()이 false인 원인은 스레드 스케줄링이나 커넥션 획득 지연일 수도 있다. [StoreHooks](../../../mock-gateway/src/main/java/com/mockpg/StoreHooks.java)에 잠금 시도 직전 훅을 추가하고 기존 afterOriginalLocked와 함께 사용한다.

**검증** — 첫 요청이 잠금을 잡은 뒤 두 번째 요청이 잠금 시도 지점에 도달했음을 확인하고 첫 요청을 해제한다. 획득 순서와 최종 CANCELED 1건, CONFLICTED 1건, HTTP 200·409를 검증한다. 동기화 대기에는 제한 시간을 두고 테스트가 실패해도 대기 중인 스레드를 해제한다.

### L-2. 장애 주입 API에 응답 지연 상한이 없다

[FaultAdminController.java L34–47](../../../mock-gateway/src/main/java/com/mockpg/FaultAdminController.java#L34) · [CancellationController.java](../../../mock-gateway/src/main/java/com/mockpg/CancellationController.java#L38)

음수만 거부하고 delayMillis를 Thread.sleep에 그대로 전달한다. 테스트 설정 실수로 요청 스레드가 장시간 점유될 수 있다. 기본 비활성화 정책을 유지하면서 DELAY_AFTER_SAVE에 상한을 둔다. 60초는 권장 예시다. originalExtTxId 길이도 취소 API와 동일하게 64자로 제한한다.

**검증** — 예약 API에서 상한값은 허용하고 상한 초과, 음수, 65자 ID는 400으로 거부한다. 상한값 테스트는 예약 후 초기화해 실제 지연을 기다리지 않는다.

## 검증 기록과 수정 후 확인

리뷰 시점에 아래 명령으로 CancellationControllerTest 19건과 FaultInjectionDisabledTest 1건이 모두 통과했다. 전체 프로젝트 회귀 테스트는 실행하지 않았다.

```sh
./gradlew --offline :mock-gateway:test --tests '*Cancellation*' --tests '*FaultInjection*' --rerun-tasks
```

수정 후에는 추가한 테스트를 포함해 위 명령을 다시 실행하고, 다음 명령으로 Mock 전체 회귀와 앱의 Mock 재시작 인수 테스트를 확인한다. 실행하지 못한 항목은 이유를 보고한다.

```sh
./gradlew :mock-gateway:test
./gradlew :test --tests '*MockRestartAcceptanceTest'
git diff --check
```

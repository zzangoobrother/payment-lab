# Phase 2b 최종 코드 리뷰 — 복구 작업 목록의 입력 검증

2026-12-20 · 기준 커밋 `cd23b52` · High 0건, Medium 2건, Low 1건 · **조건부 승인**

## Claude Code 작업 요청

[설계 §5.7](../specs/2026-12-19-phase2b-cancel-design.md#L332)에 따라 `GET /v1/ops/recovery-tasks`의 M-1, M-2, L-1을 수정한다. [OpsRecoveryTaskApiTest](../../../src/test/java/com/paymentlab/ops/api/OpsRecoveryTaskApiTest.java)에 회귀 테스트를 먼저 추가하고 기존 구현에서 실패하는지 확인한다. 수정 후 [README 운영 API](../../../README.md#L164)에 날짜 정밀도와 허용 범위, 빈 필터 처리 규칙을 기록한다.

취소 상태 전이, 멱등성, 원장 중복 방지, 응답 유실 복구, PARKED 격리, 늦은 TX2와 실패 기록기의 경합, 운영 재시도와 감사 로그에서는 추가 결함을 발견하지 못했다. 기존 최종 리뷰 F-1~F-8 반영 후 남은 작업은 목록 조회에 한정한다.

## Medium

### M-1. 나노초 경계에서 작업이 잘못 포함되거나 누락된다

[OpsRecoveryTaskController.java L54–58](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L54) · [OpsRecoveryTaskService.java L93–98](../../../src/main/java/com/paymentlab/ops/application/OpsRecoveryTaskService.java#L93)

API가 나노초 단위 Instant를 받아 DATETIME(6) 컬럼과 비교한다. MySQL 통합 테스트에서 생성 시각이 `T = 2026-12-16T01:00:00Z`인 작업을 기준으로 다음 결과를 확인했다.

| 요청 조건 | 기대 | 실제 |
|---|---|---|
| `from=2026-12-16T01:00:00.000000001Z` | T 작업 제외 | 포함 |
| `to=2026-12-16T01:00:00.000000001Z` | T 작업 포함 | 제외 |

**수정 권장** — 기존 입력을 유지하려면 원본 시각으로 from ≤ to를 먼저 검증하고, 두 경계 모두 마이크로초 단위로 올림한 뒤 조회한다. 이미 마이크로초에 맞는 값은 유지한다. 저장 가능한 시각에 대해 이 방식은 `from ≤ created_at < to`를 보존한다. 단순 절삭은 위 오류를 재현한다. 대안으로 마이크로초보다 정밀한 입력을 400으로 거절하려면 변경된 계약을 문서와 테스트에 명시한다.

**회귀 테스트** — T와 T+1µs에 각각 작업을 저장한다. 올림 방식에서는 T+1ns를 from으로 주면 뒤 작업만, to로 주면 앞 작업만 반환해야 한다. 정확한 T와 T+1µs 경계, 같은 from과 to의 빈 결과, 올림 후 같아지는 역순 범위의 400도 확인한다. 결과는 작업 ID로 검증한다.

### M-2. DB 범위를 벗어난 날짜가 조회 쿼리까지 전달된다

[OpsRecoveryTaskController.java L74–82](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L74)

`from=+10000-01-01T00:00:00Z`는 Instant.parse를 통과했다. MockMvc에서 MySQL의 `Incorrect DATETIME value`를 포함한 JpaSystemException이 ServletException으로 전파됐다. 실제 HTTP 요청에서는 500으로 이어질 수 있다.

**수정 권장** — from과 to에 동일한 UTC 범위 검증을 적용한다. DATETIME(6)의 지원 범위인 `1000-01-01T00:00:00Z`부터 `9999-12-31T23:59:59.999999Z`까지를 허용하고 범위 밖이면 조회 전에 400 INVALID_REQUEST로 응답한다. 정밀도 변환 후 상한을 넘는 값도 차단한다.

**회귀 테스트** — 두 파라미터 각각에 최솟값과 최댓값, 하한 미만, 상한 초과, 10000년을 넣고 정상 경계는 200, 범위 위반은 400과 오류 코드를 확인한다. 양의 확장 연도는 MockMvc의 `.param()`으로 전달하거나 URL에서 더하기 기호를 `%2B`로 인코딩한다.

## Low

### L-1. 단일 빈 필터가 전체 조회로 처리된다

[OpsRecoveryTaskController.java L42–65](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L42) · [기존 반복 필터 테스트](../../../src/test/java/com/paymentlab/ops/api/OpsRecoveryTaskApiTest.java#L383)

서로 다른 상태의 작업 4건을 넣고 인증된 요청을 보냈다. `?state=`와 `?outcome=` 모두 200으로 4건 전체를 반환했다. `?state=PENDING&state=`는 기존 테스트대로 400이다. 단일 빈 값은 바인딩 과정에서 빈 목록이나 null이 되어 필터가 사라진다.

**수정 권장** — 원본 파라미터의 존재 여부와 빈 값을 구분한다. state와 outcome을 생략하면 필터 없이 조회하고, 명시적으로 빈 값을 보내면 400 INVALID_REQUEST를 반환한다. 기존 다중 상태 조회와 인증 처리 순서를 유지한다.

**회귀 테스트** — 단일 빈 state와 outcome, 빈 값이 앞뒤에 섞인 반복 state를 각각 검증한다. 필터 생략, 정상 outcome, 유효한 복수 state는 200과 반환 ID를 확인한다.

## 검증 기록과 수정 후 확인

리뷰 기준 커밋에서 앱 428건과 Mock Gateway 92건, 총 **520건 통과**를 확인했다. 실패·오류·건너뜀 모두 0건이다. `git diff --check 73eec8e..HEAD`도 통과했다. 위 세 현상은 별도의 임시 MySQL 통합 테스트에서 재현했으며 기존 520건에 포함되지 않는다.

수정 후 아래 명령을 실행하고 항목별 변경 내용, 선택한 날짜 처리 규칙, 테스트 결과와 미반영 사유를 보고한다.

```sh
./gradlew --offline :test --tests '*OpsRecoveryTaskApiTest' --rerun-tasks
./gradlew --offline clean build
git diff --check
```

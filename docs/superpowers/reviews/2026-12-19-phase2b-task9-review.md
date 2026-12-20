# Phase 2b Task 9 코드 리뷰 — 운영 API와 감사 로그

2026-12-19 · High 0건, Medium 2건, Low 2건 · **M-1과 M-2 수정 후 Task 10 진행 권장**

## Claude Code 작업 요청

커밋 `185ba6f`를 [구현 계획 Task 9](../plans/2026-12-19-phase2b-cancel.md#L471)와 [설계 §5.7](../specs/2026-12-19-phase2b-cancel-design.md#L328)에 대조한다. 아래 네 항목은 리뷰 중 저장소 외부에서 임시 테스트로 재현했다. [OpsRecoveryTaskApiTest](../../../src/test/java/com/paymentlab/ops/api/OpsRecoveryTaskApiTest.java)와 필요한 서비스 테스트에 정식 회귀 사례를 추가하고, 수정 전 실패와 수정 후 통과를 확인한다. M-1과 M-2를 우선하고 L-1과 L-2도 함께 반영하는 것을 권장한다. 완료 후 항목별 수정 내용, 미반영 사유, 실행한 검증과 결과를 보고한다.

## Medium

### M-1. 검증한 운영자 ID와 감사 로그에 기록한 값이 다르다

[OpsAuthInterceptor.java L32–39](../../../src/main/java/com/paymentlab/ops/api/OpsAuthInterceptor.java#L32) · [OpsRecoveryTaskController.java L62–65](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L62)

인터셉터는 getHeader로 첫 번째 운영자 ID를 검증한다. 재시도 컨트롤러는 같은 헤더를 @RequestHeader String으로 다시 바인딩하므로 여러 값이 쉼표로 합쳐질 수 있다. 검증을 통과한 값과 감사 로그에 기록되는 값이 달라진다.

**재현 결과** — 유효한 테스트 토큰으로 실행 시각이 미래인 PENDING 작업의 재시도를 요청했다. MockMvc에서 X-Operator-Id에 `first`와 `second`를 별도 값으로 전달하자 HTTP 200이 반환됐고, 감사 로그 한 행에 허용 형식을 벗어난 `first,second`가 저장됐다.

**수정 권고**

1. 인터셉터에서 getHeaders로 X-Ops-Token과 X-Operator-Id가 각각 정확히 한 번 전달됐는지 확인한다. 누락·중복·형식 오류는 401 OPS_UNAUTHORIZED로 처리한다.
2. 검증한 운영자 ID를 요청 속성에 저장한다. 컨트롤러는 같은 속성 이름을 사용해 @RequestAttribute로 읽고 서비스에 전달한다. 토큰은 요청 속성에 복사하거나 로그에 출력하지 않는다.
3. 기존 토큰 비교 방식과 운영자 ID 규칙 `^[A-Za-z0-9_-]{1,64}$`를 유지한다.

**회귀 테스트** — 중복 운영자 ID와 중복 토큰을 각각 검증한다. 유효한 첫 값 뒤에 두 번째 값이 있어도 조회와 재시도 모두 401이어야 한다. 재시도 거부 시 작업 행 전체와 version이 유지되고 감사 로그는 0건이어야 한다. 정상 재시도에서는 검증한 단일 ID가 감사 로그에 정확히 저장되는지 확인한다. 중복 토큰은 추가 검증 대상이다.

### M-2. 반복 state에 빈 값이 섞이면 목록 조회에서 예외가 발생한다

[OpsRecoveryTaskController.java L42–59](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L42) · [OpsErrorHandler.java](../../../src/main/java/com/paymentlab/ops/api/OpsErrorHandler.java)

**재현 결과** — 인증된 목록 요청에 `state=PENDING&state=`를 전달하자 Spring MVC가 빈 값을 null 요소로 변환했다. 리스트 자체는 비어 있지 않아 58행의 EnumSet.copyOf에서 NullPointerException이 발생했다. MockMvc에서는 기대한 400 응답 대신 ServletException이 전파됐다.

**수정 권고** — EnumSet을 만들기 전에 리스트 내부의 null 요소를 검사하고 OpsException(INVALID_REQUEST)을 던진다. 오류 처리기에서 NullPointerException 전체를 400으로 매핑하면 다른 구현 오류까지 숨길 수 있다.

**회귀 테스트** — MockMvc의 `.param("state", "PENDING", "")`로 재현한다. 빈 값이 첫 번째인 경우와 미지원 상태가 섞인 경우도 400 INVALID_REQUEST를 확인한다. state 생략과 유효한 상태 여러 개를 전달하는 요청은 기존대로 200을 반환해야 한다.

## Low

### L-1. page와 size의 곱이 JPA의 offset 범위를 넘는다

[OpsRecoveryTaskController.java L47–51](../../../src/main/java/com/paymentlab/ops/api/OpsRecoveryTaskController.java#L47) · [OpsRecoveryTaskService.java L41–44](../../../src/main/java/com/paymentlab/ops/application/OpsRecoveryTaskService.java#L41)

**재현 결과** — `page=2147483647`과 기본 size 20으로 조회하자 Spring Data에서 `InvalidDataAccessApiUsageException: Page offset exceeds Integer.MAX_VALUE`가 발생했다.

**수정 권고** — 기존 page·size 검증에 `(long) page * size > Integer.MAX_VALUE` 조건을 추가한다. 곱셈 전에 long으로 변환하고 초과 시 400 INVALID_REQUEST를 반환한다.

**회귀 테스트** — 재현값 외에 size 100에서 page 21474836은 허용하고 21474837은 거부하는 경계를 확인한다. 경계 검증은 서비스 대역으로 수행해도 된다.

### L-2. 작업 잠금 대기 중 lease가 만료돼도 재시도가 거부된다

[OpsRecoveryTaskService.java L58–76](../../../src/main/java/com/paymentlab/ops/application/OpsRecoveryTaskService.java#L58) · [RecoveryTask.retryNow](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java)

**재현 결과** — 작업을 선점한 뒤 저장소 대역이 findForUpdateById 호출 중 테스트 시계를 31초 전진시키고 실제 저장소에서 작업을 읽도록 했다. 기본 30초 lease가 만료됐지만 서비스가 잠금 전에 읽은 시각으로 판정해 TASK_IN_PROGRESS를 던졌다. 이 테스트는 시계와 대역으로 대기 시간을 모사했다. 실제 DB 잠금 경합은 발생시키지 않았다.

**수정 권고** — findForUpdateById로 작업을 잠근 직후 `clock.instant().truncatedTo(ChronoUnit.MICROS)`를 한 번 읽는다. retryNow와 감사 로그 생성에 같은 값을 사용한다. DATETIME(6) 정밀도에 맞춘 마이크로초 절삭을 유지한다.

**회귀 테스트** — 잠금 획득 시각이 lease_until과 같으면 409 TASK_IN_PROGRESS, 만료 시각을 지났으면 200을 확인한다. 성공 시 next_run_at과 감사 로그 created_at이 잠금 획득 이후 시각과 일치해야 한다. 고정 시각 반복 요청의 version과 감사 로그 중복 방지 테스트도 유지한다.

## 유지할 동작

- 운영 토큰 설정이 비어 있으면 조회·재시도를 모두 거부한다. 토큰 값을 임의로 다듬지 않고 MessageDigest.isEqual로 비교하며 로그에 남기지 않는다.
- 작업 변경과 감사 로그 저장을 한 트랜잭션에서 처리한다. 감사 로그 저장 실패 시 작업 변경도 롤백한다. 변경 없는 요청과 401·404·409 응답에는 감사 로그를 남기지 않는다.
- 재시도는 조회 작업만 예약한다. 목록은 next_run_at, id 순으로 정렬하며 금액·외부 거래 ID·요청 ID를 응답에 포함하지 않는다.

## 검증 기록과 수정 후 확인

리뷰 당시 앱 전체 테스트 **410건 통과**, 실패·오류·건너뜀 각 0건을 확인했다. OpsRecoveryTaskApiTest 15건과 OpsDisabledTest 1건이 포함된 수치다. `git diff --check 224ac5a`도 통과했다. 위 네 항목을 별도로 검사한 임시 테스트는 **4건 모두 실패**했으며 기존 410건에는 포함되지 않는다.

수정 후 운영 모듈 테스트와 앱 전체 회귀를 실행하고 신규 테스트를 포함한 결과를 보고한다.

```sh
./gradlew --offline :test --tests 'com.paymentlab.ops.*' --rerun-tasks
./gradlew --offline :test --rerun-tasks
git diff --check
```

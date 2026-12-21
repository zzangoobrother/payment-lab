# Phase 2c Task 9 코드 리뷰

대상 커밋 `d82b77c`, `4fa1212` · [설계 §6](../specs/2026-12-20-phase2c-routing-design.md#6-테스트)

## Claude Code 작업 요청

다음 인수 테스트와 운영 문서를 보강하세요. 현재 운영 코드에서 중복 승인이 발생했다는 증거는 없습니다.

### 1. Medium — B 응답 유실 후 복구가 승인을 재전송해도 통과 가능

[RoutingAcceptanceTest.java L170–192](../../../src/test/java/com/paymentlab/acceptance/RoutingAcceptanceTest.java#L170)

현재 조회 대상과 A 호출 0건, 내부 원장 1건만 검사합니다. 복구가 B에 동일한 merchantRequestId로 승인을 다시 보낸 뒤 조회하면 Mock은 기존 승인 행을 반환하므로 현재 단언을 모두 만족할 수 있습니다. [AuthorizationStore.java L78–86](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L78)에서 authorizeCalls는 요청마다 증가합니다.

- worker 실행 전과 후에 B의 authorizeCalls와 approvedCount가 각각 1인지 검증하세요. 최초 요청이 실제로 저장된 응답 유실인지도 확인됩니다.
- 이번 runOnce에서 B 조회 1건과 조회 요청의 merchantRequestId가 B 시도의 값인지 확인하세요. DEAD 조회를 탐지하는 기존 spy 검증도 유지하세요.
- L95–113의 A 응답 유실 복구에도 같은 방식으로 A 승인 호출 수가 1로 유지되는지 확인하세요.

### 2. Low — HALF_OPEN 거절 집계 여부를 직접 검사

[RoutingAcceptanceTest.java L199–232](../../../src/test/java/com/paymentlab/acceptance/RoutingAcceptanceTest.java#L199)

거절이 실패 1건으로 잘못 집계돼도 이후 성공 2건에서 장애율이 1/3로 50% 미만이므로 조기에 CLOSED가 될 수 있습니다. 성공으로 잘못 집계해도 최종 상태는 같습니다.

- pay 직후 두 회로 각각 getMetrics().getNumberOfBufferedCalls()가 0인지 검사하세요. 허가 거절 자체의 카운터는 별도입니다.
- onSuccess 1·2회 뒤 HALF_OPEN, 3회 뒤 CLOSED를 확인하세요.

### 3. Low — 정책 갱신 주기를 반영 시간 상한으로 안내

[README.md L218](../../../README.md#L218) · [RoutePolicyCache.java L43–55](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyCache.java#L43)

계획의 ‘최대 30초’ 문구를 따랐지만 구현은 fixedDelay입니다. 이전 갱신 완료 후 30초를 기다리고 적재가 끝나야 교체합니다. DB 지연이나 갱신 실패 시 기존 버전이 더 오래 유지될 수 있습니다. 기본 갱신 간격과 다음 성공 시 반영된다는 점을 명시하세요.

## 검증 방법

두 클래스가 모두 포함되도록 `./gradlew --offline :test --tests '*Routing*AcceptanceTest' --rerun-tasks`를 사용하세요. 계획의 `*RoutingAcceptanceTest`는 자동 전이 클래스를 포함하지 않습니다.

리뷰 시 위 명령으로 8건 통과(라우팅 6건, 자동 전이 2건). git diff 7831513 HEAD --check 통과. payment에서 recovery·ops 직접 import 0건. 전체 clean build와 인수 테스트 5회 반복은 이번 리뷰에서 실행하지 않았습니다.

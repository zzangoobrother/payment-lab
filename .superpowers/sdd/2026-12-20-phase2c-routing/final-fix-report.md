# Phase 2c 최종 리뷰 반영 보고

| 항목 | 변경 | 테스트 | RED/GREEN |
|---|---|---|---|
| Minor 1 | application.yml `spring.task.scheduling.pool.size: 2`(한국어 주석). README 정책 갱신 문장은 정확해서 그대로 | `PaymentLabApplicationTests`(기존 풀 컨텍스트)에 풀 크기 2 단언 | RED: 풀 1로 실패 → GREEN |
| Minor 2 | `ResilienceProperties` bulkhead를 `requirePositive`로 | 신규 `ResiliencePropertiesTest`(0, -1) | RED(0 허용) → GREEN. 기존 `ResilientPaymentGatewayTest.bulkheadFull...`이 0을 쓰고 있어 max 1 + 자리 선점으로 수정 |
| Minor 4 | README "업그레이드" 한 줄 | 문서 | - |
| Minor 6 | `GatewayConfig.requireNoAllMethodRetry`(속성 이름만 메시지), `paymentGateway`에서 호출. README 운영 주의에 기동 거부 명시 | `GatewayConfigTest`(시스템 속성 try/finally, 컨텍스트 미생성) | RED(no-op 스텁) → GREEN |
| Minor 7 | `DeadGateway`를 `localhost:9`로 통일(DEAD2도 동일), Javadoc의 컨텍스트 공유 주장 삭제 | 기존 DEAD 사용 테스트 | GREEN |
| Rec 4 | `NotSentReasonSyncTest` | 포트 값이 모두 도메인에 존재하고, 도메인 단독 값은 `CONFIRMED_NOT_PROCESSED`뿐임을 고정 | 처음부터 GREEN(회귀 고정용) |

decisions.md Phase 2c 이월 목록에 5개 후속 항목을 추가했다.

## 결과
- 전체 `:test --rerun-tasks`: 556건, 실패 0 (첫 실행에서 `bulkheadFullReleasesCircuitPermission` 1건 실패 → 위 Minor 2 수정 후 통과)
- `*AcceptanceTest --rerun-tasks` 3회: 모두 BUILD SUCCESSFUL (수정 전 main 기준 실행, 이후 변경은 단위 테스트 1개 뿐이며 전체 재실행에서 통과)

## 우려
- 두 NotSentReason enum은 값 집합이 완전히 같지 않다(도메인에 `CONFIRMED_NOT_PROCESSED` 추가). 테스트는 "포트 ⊆ 도메인"을 고정한다.

# Phase 2a Task 3 코드 리뷰 — 앱과 Mock 테스트 시계 동기화

2026-12-18 · 검토 커밋 `11e683a` · High 0건, Medium 1건, Low 3건

**리뷰 판정은 통과다.** Task 4 착수를 막는 결함은 발견하지 못했다. 복구 테스트에서 시간 경계를 정확히 검증할 수 있도록 M-1을 우선 보강한다.

## Claude Code 작업 요청

[구현 계획 Task 3](../plans/2026-12-18-phase2a-recovery.md#L177)과 현재 코드를 대조해 아래 지적을 검토하고 타당한 항목을 **Task 3 테스트 코드와 테스트 지원 클래스에 반영**한다. 운영 코드 변경과 Task 4 구현은 이번 범위에서 제외한다. 항목별 반영 내용, 미반영 사유, 실제 실행한 테스트 결과를 보고한다.

다음 동작을 유지한다.

- 테스트 전용 `@Primary MutableClock`을 사용하고 매 테스트 시작 시 앱과 Mock의 시각을 초기화한다.
- Mock의 승인 유효 기한은 5분으로 유지한다.
- [PaymentServiceIntegrationTest](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L65)에서 게이트웨이 호출 직전에 두 시계를 7초 이동한다. Clock 호출 횟수에 의존하는 순차 stub을 다시 도입하지 않는다.
- TX1 생성 시각, TX2 갱신 및 원장 생성 시각, UNKNOWN의 다음 조회 시각과 응답 유실 시 거래 건수에 대한 기존 단언을 유지한다.

## M-1. 시계가 수십 초 어긋나도 동기화 테스트가 통과한다

[TestTimeTest.java L31–50](../../../src/test/java/com/paymentlab/support/TestTimeTest.java#L31)

현재 set 테스트는 초기화 시각과 같은 T를 다시 설정하고, T보다 4분 및 6분 앞선 요청에 대한 승인 결과를 검사한다. Mock이 앱보다 30초 빠르거나 느려도 두 단언은 통과한다. advance 테스트도 정확한 만료 경계를 확인하지 않는다.

- 초기값과 다른 시각을 설정한다. 마이크로초가 포함된 값으로 `T.plusSeconds(37).plusNanos(123_456_000)`을 사용할 수 있다.
- set과 advance 직후 각각 주입된 앱 Clock의 시각을 기대값과 비교한다. 기대값은 테스트 입력에서 직접 계산한다.
- 동일한 기대 시각을 기준으로 아래 두 승인 요청을 보내 Mock의 판정을 검증한다. 기존 authorizeStatus처럼 매 요청에 새 requestId를 사용해야 기존 승인 기록이 만료 검증에 영향을 주지 않는다.

```java
private void assertMockClockAt(Instant expected) {
    Instant boundary = expected.minus(Duration.ofMinutes(5));
    assertThat(authorizeStatus(boundary)).isEqualTo(200);
    assertThat(authorizeStatus(boundary.minusNanos(1_000))).isEqualTo(410);
}
```

정확히 5분이면 승인 가능하고 5분보다 1μs 더 지났으면 만료된다. 두 단언을 함께 사용하면 마이크로초 단위의 시각 오차를 잡을 수 있다. 실제 대기나 새 Mock 관리 API는 필요하지 않다.

## L-1. Mock 시각 변경이 실패하면 앱 시계만 이동한다

[TestTime.java L21–28](../../../src/test/java/com/paymentlab/support/TestTime.java#L21)

현재 set은 앱 시계를 먼저 바꾼다. Mock 관리 API가 요청을 거절하면 앱만 새 시각에 남는다. 특히 게이트웨이 spy 안에서 발생한 예외는 결제 예외 처리 경로로 들어갈 수 있다.

- 입력 시각이 null인지 먼저 검사하고, Mock 시각 변경 요청이 성공한 후 로컬 시계를 변경한다. advance도 같은 경로를 사용한다.
- MockGatewayClient가 변경 요청에 예외를 던지는 단위 테스트를 추가한다. 호출자에게 예외가 전파되고 앱 시각은 변경 전 값인지 확인한다.
- Mock이 변경을 적용한 후 응답이 유실되면 원격 상태는 알 수 없다. 호출 순서 변경만으로 양쪽 시계의 원자적 변경을 보장하지는 않는다.

## L-2. MutableClock.withZone이 요청한 시간대를 무시한다

[MutableClock.java L31–36](../../../src/test/java/com/paymentlab/support/MutableClock.java#L31)

현재 withZone은 항상 자신을 반환해 Asia/Seoul을 요청해도 getZone이 UTC다. 현재 테스트는 UTC만 사용하지만 시간대가 필요한 테스트에서는 잘못된 결과를 낼 수 있다.

- 기본 생성자는 UTC를 유지한다. 요청한 ZoneId가 다르면 같은 `AtomicReference<Instant>`를 공유하는 시계 객체를 반환한다. 동일 시간대라면 기존 객체를 재사용해도 된다.
- 원본 시계가 UTC를 유지하고 파생 시계는 요청한 시간대를 반환하는지 검증한다. 원본의 set과 advance 후 양쪽 instant가 같은 값으로 이동하는지도 확인한다.

## L-3. 테스트 지원 코드의 중복을 정리한다

- [TestTimeTest](../../../src/test/java/com/paymentlab/support/TestTimeTest.java#L15)의 testTime 필드는 [IntegrationTest](../../../src/test/java/com/paymentlab/support/IntegrationTest.java#L79)의 protected 필드와 중복되므로 상속받은 필드를 사용한다.
- [TestClockConfig](../../../src/test/java/com/paymentlab/support/TestClockConfig.java)와 IntegrationTest가 각각 만드는 MockGatewayClient는 테스트 빈 하나로 공유하는 방안을 검토한다. 매 테스트의 reset 및 시각 초기화 순서는 유지한다.
- TestClockConfig의 미사용 Clock import를 제거한다. 테스트 지원 코드에 반복되는 기본 시각을 공통 상수로 관리하되, 결제 시각 검증에 쓰는 기대값의 의미는 유지한다.
- MutableClock.advance는 Task 3 계획에 명시된 인터페이스다. 직접 호출이 적다는 이유만으로 제거하지 않는다. 앱과 Mock을 함께 옮기는 통합 테스트에는 TestTime.advance를 사용한다.

## Task 7을 위한 참고 사항

AtomicReference는 개별 시각 읽기와 쓰기를 보호한다. TestTime.advance의 읽기, 원격 요청, 로컬 갱신 전체는 동시에 실행하면 서로 영향을 줄 수 있다. 향후 lease 재선점 테스트에서는 작업자 A가 선점한 뒤 대기 지점에 도달했는지 확인하고, 테스트 제어 스레드에서만 lease 만료 이후로 시계를 옮긴다. 작업자 B의 재선점과 확정이 끝나면 A를 재개해 늦은 결과가 폐기되는지 검증한다. 이번 작업에서 Task 7을 구현할 필요는 없다.

## 검증 기록과 완료 기준

리뷰 중 아래 명령을 실행했다. TestTimeTest 2건과 PaymentServiceIntegrationTest 24건이 모두 통과했다. 실패·오류·제외는 0건이며 빌드는 29초가 걸렸다. 커밋 변경분의 `git diff --check`도 통과했다. 전체 테스트 스위트는 재실행하지 않았다.

```bash
./gradlew --offline :test --tests '*TestTimeTest' --tests '*PaymentServiceIntegrationTest' --rerun-tasks
```

수정 후에는 다음 항목을 확인한다.

- [x] set과 advance 양쪽에서 정확히 5분인 요청과 5분 + 1μs인 요청의 결과를 검증한다.
- [x] 위 집중 테스트와 새로 추가한 단위 테스트를 실행한다. 새 클래스가 기존 필터에 포함되지 않으면 별도로 지정한다.
- [x] `./gradlew test`로 앱과 Mock 전체 회귀를 확인하고 `git diff --check`를 실행한다.
- [x] M-1, L-1, L-2, L-3의 반영 여부와 수정 후 검증 결과를 보고한다.

## 반영 결과

2026-12-18 커밋 `8eb1db0`에서 M-1, L-1, L-2, L-3을 모두 반영했다. 미반영 항목은 없다. 테스트 코드와 테스트 지원 클래스만 바꿨고, 운영 코드(`src/main`, `mock-gateway/src/main`)는 그대로다. 다음 동작도 유지했다.
- `@Primary MutableClock`
- 매 테스트 시작 시 앱·Mock 시각 초기화
- 유효 기한 5분
- 게이트웨이 호출 직전 7초 이동
- 순차 stub을 다시 쓰지 않음
- 기존 결제 시각 단언

### 수정 전 재현

수정 전 동작으로 되돌려 새 테스트가 실패하는지 확인했다.
- `TestTime.set`의 기존 순서(앱 먼저)와 기존 `withZone`으로 되돌리면 `TestTimeUnitTest` 3건과 `MutableClockTest` 1건이 실패한다.
- Mock 시계를 앱보다 30초 어긋나게 하면 강화한 `TestTimeTest` 2건이 모두 실패한다. 이전 테스트(4분·6분 검사)는 이 어긋남을 잡지 못했다.

### 항목별 반영

| 항목 | 반영 |
|---|---|
| M-1 μs 경계 검증 | set 테스트는 `BASE_TIME + 37s + 123_456_000ns`, advance 테스트는 `+90s + 654_321_000ns`처럼 초기값과 다른 시각을 쓴다. 두 경우 모두 직후에 주입된 앱 `Clock`이 기대값과 같은지 확인하고, `assertMockClockAt(expected)`로 Mock 시각을 확인한다. 이 메서드는 `expected − 5분`이면 200, 그보다 1μs 이르면 410을 기대하고 매 요청에 새 requestId를 쓴다 |
| L-1 Mock 먼저 변경 | `TestTime.set`은 `requireNonNull` → Mock 시각 변경 → 로컬 시계 변경 순서다. `advance`도 `set`을 거친다. `TestTimeUnitTest`(4건)는 Mock이 예외를 던지면 set과 advance 모두 예외가 전파되고 앱 시각이 그대로인지 확인한다. null이면 Mock을 호출하지 않고(`verifyNoInteractions`), 성공하면 양쪽이 함께 움직인다. Mock이 변경을 적용한 뒤 응답이 유실되면 원격 상태를 알 수 없다는 한계는 클래스 주석에 적었다 |
| L-2 `withZone` | 다른 시간대를 요청하면 같은 `AtomicReference`를 공유하는 파생 시계를 돌려주고, 같은 시간대면 `this`를 돌려준다. `MutableClockTest`는 원본 UTC 유지, 파생 시계의 `Asia/Seoul`, 원본 set·advance 뒤 양쪽 instant 동일, 같은 시간대일 때 동일 객체를 확인한다 |
| L-3 중복 정리 | `TestTimeTest`의 중복 `testTime` 필드를 지우고 상속 필드를 쓴다. 미사용 import를 지웠다. `MockGatewayClient`는 `TestClockConfig`의 빈 하나로 공유하고 `IntegrationTest`가 주입받는다. 기본 시각은 `TestTime.BASE_TIME`(`2026-12-16T01:00:00Z`, 기존 값과 같음)으로 통일했다. `MutableClock.advance`는 유지했다 |

초기화 순서는 그대로다: 테이블 삭제 → Mock reset → `testTime.set(BASE_TIME)`(Mock 먼저, 다음 앱). reset과 시각 설정이 같은 클라이언트 빈을 쓴다.

### 검증

| 확인 | 결과 |
|---|---|
| `./gradlew :test --tests '*TestTimeTest' --tests '*PaymentServiceIntegrationTest' --tests '*MutableClockTest' --tests '*TestTimeUnitTest' --rerun-tasks` | 통과 |
| `./gradlew test --rerun-tasks` (컨트롤러 재확인) | 190/190 (앱 137, mock-gateway 53), 실패·건너뜀 0 |
| `git diff --check` | 출력 없음 |

범위를 좁힌 재리뷰에서 4건 모두 반영됐고 새 결함은 없었다.

### 남은 사항

- 1μs 어긋남을 직접 주입한 RED는 실행하지 않았다. 30초 어긋남으로 실패를 확인했다. 1μs 정밀도는 경계 논리(`Duration.between(requestedAt, now) > window`, 마이크로초 단위 직렬화)로 보장되는 것이며, 실행으로 증명한 것은 아니다.
- Task 7 참고: `TestTime.advance`의 "읽기 → 원격 변경 → 로컬 변경" 전체는 원자적이지 않다. lease 재선점 테스트에서는 작업자 A가 대기 지점에 도달한 것을 확인한 뒤, 테스트 제어 스레드에서만 시계를 옮긴다.

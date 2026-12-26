# Phase 5a 결제 API 호출자 신원·거래 소유권 검사 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 결제 생성·조회·취소가 호출자의 신원을 요구하고, 회원은 자기 ONLINE 거래만, 매장 단말은 POS 거래만 다루게 한다.

**Architecture:** `/v1/payments/**`의 인터셉터가 헤더를 `Caller`(회원 또는 단말)로 바꿔 컨트롤러에 넘긴다. 명령(`PayCommand`, `CancelCommand`)은 `Caller`를 필수로 가지며, 서비스는 `Caller`에게 "네 거래인가"와 "네 멱등성 범위는"만 묻는다. 소유권은 행을 잠그기 전에 스칼라 조회로 판정하고, 아니면 없는 거래와 같은 404를 낸다.

**Tech Stack:** Java 21, Spring Boot 4.2.0(Web MVC, Data JPA), MySQL 9.7, Flyway, Testcontainers, JUnit 5, AssertJ, Mockito 스파이(`@MockitoSpyBean`), MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-26-phase5a-ownership-design.md`(이하 "설계", 커밋 `6adef78`). 각 Task는 표시한 절을 함께 읽는다.

## Global Constraints

- 새 의존성을 더하지 않는다. 주석·커밋·문서는 한국어, 이름은 영어.
- 헤더 이름은 `X-Client-Token`, `X-Member-Id`, `X-Terminal-Id`. 설정은 `payment.client.online-token`(`PAYMENT_ONLINE_TOKEN`), `payment.client.pos-token`(`PAYMENT_POS_TOKEN`)이고 `local` 프로파일에도 기본값을 두지 않는다.
- 오류 코드: 신원 401 `UNAUTHENTICATED`, 생성 404 `ORDER_NOT_FOUND`, 조회·취소 404 `PAYMENT_NOT_FOUND`. 403은 쓰지 않는다.
- 멱등성 범위: 회원 `ONLINE:{memberId}`, 단말 `POS`.
- 비밀값, `orderRef`, 멱등 키는 로그에 남기지 않는다.
- 잠금 순서(주문 → 결제 → Leg → Attempt → 작업)를 지킨다. 잠그기 전에 `OrderStub`·`Payment` 엔티티를 읽지 않는다(스칼라 조회만).
- 복구 작업자, 정산, 운영 API의 코드는 고치지 않는다.
- **기존 테스트 수정 원칙(설계 O-15):** 허용하는 것은 (1) 신원 헤더·`Caller` 추가, (2) 이 계획이 이름을 적은 메서드·훅의 이름 변경, (3) 범위 `'ONLINE'`을 직접 넣는 준비 데이터를 `'ONLINE:1'`로 바꾸기뿐이다. 그 밖의 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로 확인하고, 각 Task의 끝에 `./gradlew --offline :test` 전체를 한 번 돌린다(약 4분). 필터 실행과 전체 실행을 동시에 돌리지 않는다(같은 결과 디렉터리를 쓴다).
- 고정 sleep을 쓰지 않는다. 동시성은 훅과 래치로 맞춘다.

## Review Focus

설계의 완료 조건이 직접 묻지 않지만 사용자가 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 경로를 달리 써서 인증을 비켜 감(`/v1/payments/%31`, `/v1/payments;a=b/1`, `HEAD`): 신원이 없으면 결제 내용이 나오지 않는다. (Task 1)
2. 회원 ID가 숫자처럼 보이지만 아닌 값(`01`, `+1`, `1,1`, 전각 `１`, `9223372036854775808`): 401이며 500이 아니다. (Task 1)
3. 단말이 포인트가 든 POS 주문을 결제: 주문의 회원 포인트가 정상으로 차감된다. (Task 2)
4. 회원 1의 ONLINE 키와 단말의 POS 키가 같고 POS 주문의 회원도 1: 서로 충돌하지 않는다. (Task 3)
5. 배포 전에 FAILED로 끝난 결제를 배포 뒤 같은 키로 재요청: 새 결제가 아니라 기존 결과를 재생한다. (Task 3)

## File Structure

| 파일 | 책임 | Task |
|---|---|---|
| `payment/application/Caller.java` (새) | 호출자 종류, 소유 판정, 멱등성 범위 | 1 |
| `payment/application/ClientProperties.java` (새) | 채널별 비밀값 설정과 검증 | 1 |
| `payment/api/ClientAuthInterceptor.java` (새) | 헤더 → `Caller`, 아니면 401 | 1 |
| `payment/api/PaymentWebConfig.java` (새) | 인터셉터 등록 | 1 |
| `payment/api/PaymentProblems.java` (새) | 오류 본문의 공용 생성 지점(`PaymentErrorHandler`에서 옮김) | 1 |
| `order/OrderOwner.java`, `payment/infrastructure/PaymentOwner.java` (새) | 잠금 없이 읽는 소유자 | 2 |
| `payment/application/PayHooks.java` (새) | 소유권 확인과 주문 잠금 사이의 테스트 동기화 지점(`CancelHooks`와 같은 방식) | 2 |
| `payment/application/CallerLog.java` (새) | 소유권 거부 WARN, POS 요청 INFO | 4 |
| `db/migration/V13__idempotency_member_scope.sql` (새) | 기존 멱등 행의 범위 이전 | 3 |
| `support/TestCallers.java` (새, 테스트) | 테스트의 `Caller`와 신원 헤더 | 1 |

경로의 앞은 `src/main/java/com/paymentlab/`, 테스트는 `src/test/java/com/paymentlab/`이다.

---

### Task 1: 호출자 신원과 401

설계 5.1, 5.2, 5.8. 이 Task에서는 신원만 요구하고 소유권은 아직 검사하지 않는다.

**Files:**
- Create: `Caller.java`, `ClientProperties.java`, `ClientAuthInterceptor.java`, `PaymentWebConfig.java`, `PaymentProblems.java`, `support/TestCallers.java`
- Modify: `payment/domain/PaymentErrorCode.java`, `payment/api/PaymentErrorHandler.java`, `src/main/resources/application.yml`, `support/IntegrationTest.java`
- Modify(신원 헤더 추가): `PaymentApiTest`, `CompensationRecoveryTest`, `CompensationStartTest`, `PaymentRoutingTest`, `PointAcceptanceTest`, `CancelAcceptanceTest`, `RecoveryAcceptanceTest`, `PaymentConcurrencyAcceptanceTest`
- Test: `payment/application/CallerTest.java`, `payment/application/ClientPropertiesTest.java`, `payment/api/ClientAuthTest.java`, `payment/api/ClientAuthDisabledTest.java`

**Interfaces:**
- Produces:
  ```java
  public sealed interface Caller {
      /** 이 채널의 거래를 다룰 수 있는 호출자인지. 대상을 조회하기 전에 쓴다. */
      boolean handles(Channel channel);
      boolean owns(Channel channel, long memberId);
      String idempotencyScope();
      /** 로그용. "MEMBER:1", "TERMINAL:T-01" */
      String logLabel();
      record Member(long memberId) implements Caller { }      // 0 이하는 IllegalArgumentException
      record Terminal(String terminalId) implements Caller { } // ^[A-Za-z0-9_-]{1,64}$ 아니면 IllegalArgumentException
  }
  ```
  - `ClientProperties(String onlineToken, String posToken)`: `@ConfigurationProperties("payment.client")`, 기본값 `""`
  - `ClientAuthInterceptor.CALLER_ATTRIBUTE = "com.paymentlab.payment.caller"`: 요청 속성 이름, 값은 `Caller`
  - `PaymentProblems.body(PaymentErrorCode): ProblemDetail`
  - 테스트: `TestCallers.MEMBER`(= `new Caller.Member(1)`, `TestOrders`의 회원), `TestCallers.member(long)`, `TestCallers.terminal(String)`, `TestCallers.as(Caller): RequestPostProcessor`(MockMvc), `TestCallers.headers(Caller): String[]`(`HttpRequest.Builder.headers`용), `IntegrationTest.ONLINE_TOKEN = "test-online-token"`, `IntegrationTest.POS_TOKEN = "test-pos-token"`

- [ ] **Step 1: 실패하는 단위 테스트 작성**

`CallerTest`:
```java
Caller member = new Caller.Member(1);
assertThat(member.owns(Channel.ONLINE, 1)).isTrue();
assertThat(member.owns(Channel.ONLINE, 2)).isFalse();
assertThat(member.owns(Channel.POS, 1)).isFalse();
assertThat(member.handles(Channel.ONLINE)).isTrue();
assertThat(member.handles(Channel.POS)).isFalse();
assertThat(new Caller.Member(Long.MAX_VALUE).idempotencyScope()).isEqualTo("ONLINE:9223372036854775807").hasSizeLessThanOrEqualTo(32);

Caller terminal = new Caller.Terminal("T-01");
assertThat(terminal.owns(Channel.POS, 1)).isTrue();
assertThat(terminal.owns(Channel.ONLINE, 1)).isFalse();
assertThat(terminal.handles(Channel.POS)).isTrue();
assertThat(terminal.handles(Channel.ONLINE)).isFalse();
assertThat(terminal.idempotencyScope()).isEqualTo("POS");
```
생성 거부도 확인한다: 회원 `0`, `-1`; 단말 `null`, `""`, `"T 01"`, 65자.

`ClientPropertiesTest`(`SettlementPropertiesTest`의 `ApplicationContextRunner` 방식): 둘 다 비어도 기동, 한쪽만 있어도 기동, 같은 값(`"same"`, `"same"`)이면 기동 실패, `toString()`에 값이 없음.

- [ ] **Step 2: 실패 확인**

Run: `./gradlew --offline :test --tests '*CallerTest' --tests '*ClientPropertiesTest'`
Expected: 컴파일 실패(`Caller`, `ClientProperties` 없음)

- [ ] **Step 3: `Caller`, `ClientProperties` 구현, `application.yml`에 설정 추가**

```yaml
payment:
  client:
    # 결제 API 앞단의 채널별 비밀값. 비어 있으면 그 채널의 요청은 전부 401이다. 값은 환경 변수로만 주입한다
    online-token: ${PAYMENT_ONLINE_TOKEN:}
    pos-token: ${PAYMENT_POS_TOKEN:}
```

Step 2의 명령이 통과해야 한다.

- [ ] **Step 4: 실패하는 401 테스트 작성**

`ClientAuthTest`(`IntegrationTest` 상속, MockMvc). 아래 각각을 생성(`POST /v1/payments`), 조회(`GET /v1/payments/1`), 취소(`POST /v1/payments/1/cancel`)에 보내 401과 `$.code = UNAUTHENTICATED`를 확인하고, 끝에 `payment`·`idempotency_request` 0행과 `mockGateway.stats().authorizeCalls() == 0`을 확인한다.

| 이름 | 헤더 |
|---|---|
| `missingOrWrongTokenIs401` | 토큰 없음 / `"wrong"` / 대문자로 바꾼 ONLINE 토큰 |
| `missingOrMalformedMemberIdIs401` | ONLINE 토큰 + `X-Member-Id` 없음, `""`, `0`, `-1`, `01`, `+1`, `1,1`, `１`, `9223372036854775808`, `abc` |
| `missingOrMalformedTerminalIdIs401` | POS 토큰 + `X-Terminal-Id` 없음, `""`, `T 01`, 65자 |
| `duplicateHeadersAre401` | 세 헤더 각각 같은 값으로 두 번 / 올바른 ONLINE 신원 + `X-Terminal-Id` 두 번 / 올바른 POS 신원 + `X-Member-Id` 두 번 |
| `identityOfOtherKindIs401` | ONLINE 토큰 + 두 신원 헤더 모두 / ONLINE 토큰 + 단말만 / POS 토큰 + 두 신원 헤더 모두 / POS 토큰 + 회원만 |

추가로:
- `unknownPathUnderPaymentsRequiresIdentity`: `GET /v1/payments/1/none` → 신원 없으면 401 같은 본문, 있으면 404.
- `alternatePathFormsDoNotBypassIdentity`: 결제를 하나 만든 뒤 신원 없이 `GET`을 `URI.create("/v1/payments/%31")` 꼴(실제 ID를 퍼센트 인코딩), `URI.create("/v1/payments;a=b/{id}")` 꼴로, `HEAD /v1/payments/{id}`로 보낸다. 상태는 4xx이고 본문에 `"paymentId"`가 없다.
- `unauthorizedResponseAndLogDoNotContainTokens`(`OutputCaptureExtension`): 올바른 ONLINE 토큰 + 잘못된 회원 ID를 보내고, 응답 본문과 출력에 `ONLINE_TOKEN`이 없다.

`ClientAuthDisabledTest`(`@TestPropertySource(properties = "payment.client.online-token=")`): ONLINE은 토큰 `""`, `" "`, `ONLINE_TOKEN` 모두 401. POS 토큰의 `GET /v1/payments/999999`는 404 `PAYMENT_NOT_FOUND`.

`IntegrationTest`의 `@TestPropertySource`에 `payment.client.online-token`, `payment.client.pos-token`을 상수로 넣는다.

- [ ] **Step 5: 실패 확인**

Run: `./gradlew --offline :test --tests '*ClientAuth*'`
Expected: FAIL (401 대신 400·404·200)

- [ ] **Step 6: 인터셉터와 401 구현**

- `PaymentErrorCode`에 `UNAUTHENTICATED`(401, `"호출자 인증에 실패했습니다"`)를 더한다.
- `PaymentErrorHandler`의 코드별 상태·문구를 `PaymentProblems`로 옮기고 둘 다 그것을 쓴다(`OpsProblems`와 같은 모양). 기존 문구와 상태는 바꾸지 않는다.
- `ClientAuthInterceptor`는 `/v1/payments/**`에 건다. 두 비밀값과 모두 비교한 뒤 종류를 정한다(`MessageDigest.isEqual`, 먼저 맞아도 나머지를 비교한다). 공백뿐인 설정은 어떤 값과도 맞지 않는다. 회원 ID는 `[1-9][0-9]{0,18}`을 확인한 뒤 `long` 범위를 본다.
- 헤더마다 개수를 먼저 본다. 둘 이상이면 종류와 상관없이 401이고, "없음"은 0개일 때뿐이다. 운영 인터셉터의 `singleValue`는 없음과 중복을 둘 다 `null`로 돌려주므로 그대로 옮기면 반대편 신원 헤더의 중복을 놓친다.
- "401 쓰기"는 운영 인터셉터의 방식을 복사해 둔다. `payment`와 `ops`가 서로의 `api` 패키지에 기대지 않게 하기 위해서다.

- [ ] **Step 7: 기존 HTTP 테스트에 신원 헤더 추가**

위 목록의 여덟 파일에서 `/v1/payments`를 부르는 곳마다 `TestCallers.as(TestCallers.MEMBER)` 또는 `TestCallers.headers(TestCallers.MEMBER)`를 더한다. MockMvc의 기본 요청에 헤더를 심지 않는다. 신원 없는 요청을 테스트할 수 없게 되고 호출자가 가려진다.

- [ ] **Step 8: 전체 확인과 커밋**

Run: `./gradlew --offline :test`
Expected: BUILD SUCCESSFUL. `build/test-results/test/*.xml`의 합계로 실패 0, 건수가 1524보다 크다.

```bash
git add -A src && git commit -m "결제 API에 호출자 신원을 요구한다: 채널별 비밀값과 회원·단말 헤더, 401 UNAUTHENTICATED"
```

---

### Task 2: 거래 소유권 검사

설계 5.3, 5.4(멱등성 범위 제외), 5.5, 5.8. 멱등성 범위는 이 Task에서 채널 그대로 둔다.

**Files:**
- Create: `order/OrderOwner.java`, `payment/infrastructure/PaymentOwner.java`, `payment/application/PayHooks.java`
- Modify: `order/OrderStubRepository.java`, `payment/infrastructure/PaymentRepository.java`, `payment/infrastructure/PaymentLegRow.java`, `payment/application/{PayCommand,CancelCommand,PaymentPreparation,CancelPreparation,CancelHooks,PaymentQuery}.java`, `payment/api/PaymentController.java`
- Modify(호출부): `new PayCommand(`·`new CancelCommand(`를 쓰는 테스트 전부, `CancelServiceIntegrationTest`(훅 이름), `SchemaConstraintTest`(주문 잠금 메서드)
- Test: `payment/api/PaymentOwnershipTest.java`

**Interfaces:**
- Consumes: Task 1의 `Caller`, `ClientAuthInterceptor.CALLER_ATTRIBUTE`, `TestCallers`
- Produces:
  - `PayCommand(Caller caller, String idempotencyKey, String orderRef, Channel channel, List<LegSpec> legs, String authToken, String cardGroup)`와 `cardGroup` 없는 6인자 생성자. `CancelCommand(Caller caller, String idempotencyKey, long paymentId)`. 둘 다 `caller`가 `null`이면 `NullPointerException`
  - `record OrderOwner(long orderId, Channel channel, long memberId)`, `record PaymentOwner(Channel channel, long memberId)`
  - `OrderStubRepository`: `Optional<OrderOwner> findOwner(Channel channel, String orderRef)`, `Optional<OrderStub> findForUpdateById(long id)`. `findForUpdate(Channel, String)`는 지운다
  - `PaymentRepository`: `Optional<PaymentOwner> findOwnerById(long id)`. `findChannelById`는 지운다
  - `PaymentLegRow`에 `Channel channel, long memberId`를 더한다
  - `PaymentQuery`: `public PaymentView viewOwnedBy(Caller caller, long paymentId)`, 검사 없는 `view(long)`는 **패키지 전용**으로 바꾼다(컨트롤러가 부를 수 없다)
  - `PayHooks.afterOwnershipCheck(long orderId)`, `CancelHooks.afterChannelRead` → `afterOwnerRead`로 이름 변경

- [ ] **Step 1: 실패하는 소유권 테스트 작성**

`PaymentOwnershipTest`(`IntegrationTest` 상속, MockMvc, `@MockitoSpyBean PayHooks`). A는 회원 1(`TestCallers.MEMBER`), B는 `TestCallers.member(2)`, 단말은 `TestCallers.terminal("T-01")`. "같은 본문"은 `status`, `code`, `title`, `detail`의 비교다.

| 이름 | 상황 | 단언 |
|---|---|---|
| `othersOrderCannotBePaidByCard` (O-2) | B가 A의 주문을 카드로 결제 | 404 `ORDER_NOT_FOUND`, `payment`·`idempotency_request` 0행, `authorizeCalls() == 0` |
| `othersPointsAreNotTouched` (O-3) | A에게 50,000P. B가 A의 주문을 포인트 단독, 복합으로 결제 | 둘 다 404, `PointInvariants.snapshot(jdbcTemplate, 1)`이 전후 같음 |
| `othersPaymentLooksMissingOnGet` (O-4) | B가 A의 결제를 조회, B가 `999999`를 조회 | 둘 다 404 `PAYMENT_NOT_FOUND`, 같은 본문. A의 조회는 200 |
| `othersPaymentLooksMissingOnCancel` (O-5) | B가 A의 PAID 결제와 `999999`를 취소 | 둘 다 404, 같은 본문, 결제 `PAID`, `cancelCalls() == 0` |
| `othersKeyDoesNotReplay` (O-6) | A가 `k-1`로 결제하고 `c-1`로 취소. B가 같은 키·같은 본문으로 결제와 취소 | 둘 다 404, 본문에 `paymentId` 없음 |
| `ownershipPrecedesAmountAndActivePaymentChecks` (O-8) | B가 A의 주문에 틀린 금액 / 이미 PAID인 A의 주문을 결제 / A의 FAILED 결제를 취소 | 모두 404 |
| `createNotFoundBodiesAreIdentical` (O-8a) | B가 없는 주문, A의 주문, `channel: "POS"`로 있는 POS 주문을 결제 | 세 본문이 같음 |
| `foreignOrderDoesNotWaitForLock` (O-8b) | 다른 스레드의 트랜잭션이 A의 주문 행을 `FOR UPDATE`로 쥔 채 멈춤. B가 결제 | 잠금을 놓기 전에 404. 요청은 별도 스레드에서 보내고 10초 안에 끝나야 한다 |
| `orderReplacedAfterOwnershipCheckIsNotPaid` (O-8e) | `afterOwnershipCheck`에서 다른 스레드로 주문을 지우고 같은 `orderRef`로 회원 2의 주문을 넣음(회원 2에게 포인트). A가 포인트 단독으로 결제 | 404, `payment` 0행, 회원 2의 포인트 그대로 |
| `terminalHandlesPosOnly` (O-10) | 단말이 ONLINE 주문 결제, ONLINE 결제 조회·취소 | 모두 404 |
| `memberCannotHandleOwnPosPayments` (O-10) | 단말이 회원 1의 POS 주문을 결제한 뒤 회원 1이 조회·취소, 다른 POS 주문을 `channel: "POS"`로 결제 | 모두 404 |
| `terminalPaysPosOrderWithMembersPoints` | 회원 1에게 50,000P. 단말이 회원 1의 100,000원 POS 주문을 카드 80,000 + 포인트 20,000으로 결제하고 다른 단말 `T-02`가 취소 | 201 `PAID`, 회원 1의 잔액 30,000 → 취소 200, 잔액 50,000 |

`TestOrders`에 `create(String orderRef, Channel channel, long memberId, long amount)`를 더하고, 기존 3인자 메서드는 회원 1로 그것을 부른다.

- [ ] **Step 2: 실패 확인**

Run: `./gradlew --offline :test --tests '*PaymentOwnershipTest'`
Expected: 컴파일 실패(`PayHooks` 없음). 훅을 만들고 다시 돌리면 404를 기대한 곳이 201·200(금액·활성 결제 검사에 걸리는 곳은 422·409)으로 실패한다.

- [ ] **Step 3: 명령·저장소·조회 구현**

- `PaymentPreparation.prepareAndClaim`의 순서: `authToken` 재검사 → `caller.handles(channel)` → `findOwner` → `caller.owns` → `hooks.afterOwnershipCheck` → `findForUpdateById(orderId)` → 멱등 조회(이하 그대로). 네 곳의 거부는 모두 지금의 `ORDER_NOT_FOUND` 예외다. 메서드 주석의 순서 설명을 고친다.
- `CancelPreparation.prepare`와 `findExisting`은 `findOwnerById`로 읽고 소유자가 아니면 404다. `findExisting`에서 결제가 없을 때의 `NoSuchElementException`은 그대로 둔다.
- 컨트롤러는 `@RequestAttribute(ClientAuthInterceptor.CALLER_ATTRIBUTE) Caller caller`로 받는다. 속성이 없으면 처리되지 않는다.
- `toString`: `PayCommand`의 직접 쓴 `toString`에 `caller`를 넣되 지금처럼 `authToken`은 가린다.

- [ ] **Step 4: 기존 테스트의 호출부 수정**

- `new PayCommand(`, `new CancelCommand(`에 `TestCallers.MEMBER`를 첫 인자로 넣는다. 결제한 주문이 회원 1이 아니면 그 회원을 쓴다.
- `SchemaConstraintTest`의 `findForUpdate(Channel, String)` 세 곳: 잠금 두 곳은 `findForUpdateById(id)`, 대소문자 구분을 보는 한 곳은 `findOwner`로 얻은 ID를 `findById`로 읽어 저장된 `orderRef`를 돌려주게 바꾼다(입력한 참조를 돌려주면 검증이 사라진다). 단언은 그대로다.

- [ ] **Step 5: 통과 확인**

Run: `./gradlew --offline :test --tests '*PaymentOwnershipTest' --tests '*PaymentApiTest' --tests '*CancelServiceIntegrationTest' --tests '*SchemaConstraintTest'`
Expected: PASS

- [ ] **Step 6: 전체 확인과 커밋**

Run: `./gradlew --offline :test` → BUILD SUCCESSFUL

```bash
git add -A src && git commit -m "결제 생성·조회·취소에서 거래 소유권을 검사한다: 남의 거래는 없는 거래와 같은 404"
```

---

### Task 3: 회원별 멱등성 범위와 V13

설계 5.4의 범위 부분, 5.6.

**Files:**
- Create: `src/main/resources/db/migration/V13__idempotency_member_scope.sql`
- Modify: `payment/application/{PaymentPreparation,CancelPreparation}.java`
- Modify(준비 데이터): `PaymentServiceIntegrationTest`의 `'ONLINE', 'CREATE_PAYMENT', 'K-1'` → `'ONLINE:1'`
- Test: `payment/infrastructure/V13MigrationTest.java`, `payment/MemberIdempotencyScopeTest.java`, `payment/CancelCircuitTest.java`(추가)

**Interfaces:**
- Consumes: `Caller.idempotencyScope()`, `TestCallers`, `TestOrders.create(orderRef, channel, memberId, amount)`, `CancelHooks.afterIdempotencyMiss`

- [ ] **Step 1: 실패하는 테스트 작성**

`MemberIdempotencyScopeTest`(`IntegrationTest` 상속, MockMvc. 앞의 둘은 두 스레드가 각자의 신원 헤더로 HTTP 요청을 보내고 래치로 동시에 출발):
- `twoMembersPayWithSameKey` (O-7): 회원 1·2가 `K-1`로 각자의 주문을 동시에 결제. 둘 다 201 `PAID`, 응답의 `paymentId`가 각자의 결제, 결제 2건, 범위는 `ONLINE:1`과 `ONLINE:2`.
- `twoMembersCancelWithSameKey` (O-8c): 회원 1·2가 `C-1`로 각자의 PAID 결제를 동시에 취소하고 각자 다시 보냄. 네 응답 모두 200 `CANCELED`, 각 응답의 `paymentId`는 각자의 것, `CANCEL_PAYMENT` 행 2건의 범위가 회원별, `cancelCalls() == 2`.
- `memberAndTerminalWithSameKeyDoNotCollide`: 회원 1이 ONLINE 주문을, 단말이 회원 1의 POS 주문을 같은 `K-1`로 결제. 둘 다 201, 범위는 `ONLINE:1`과 `POS`.
- `sameMemberReusingKeyForOtherOrderIsRejected`: 회원 1이 `K-1`로 다른 주문을 결제하면 409 `IDEMPOTENCY_KEY_REUSED`.

`CancelCircuitTest`에 추가 (O-8d). 둘 다 시작 전에 회원 2가 자기 결제를 `c-same`으로 취소해 둔다. 이 취소도 Mock 호출 수에 들어가므로, 호출 수는 준비가 끝난 뒤의 값에서 늘어난 만큼으로 단언한다:
- `circuitOpenRecheckReplaysOwnRowNotOthers`: 기존 `sameKeyConcurrentCancelReplaysEvenIfCircuitOpened`와 같은 절차. 회원 1의 X는 회원 1의 Y의 결과를 재생한다. 호출 증가 1.
- `circuitOpenRecheckIgnoresOthersRow`: 회원 1의 결제가 PAID이고 회로가 열린 상태에서 `c-same`으로 취소 → `PROVIDER_UNAVAILABLE`. 호출 증가 0, 회원 1의 `CANCEL_PAYMENT` 행 없음.

`V13MigrationTest` (O-13, `V4MigrationTest`의 `withMigratedDb` 방식, `"12"` → `"13"`):
- 앞: 회원 1의 ONLINE 결제, 회원 2의 ONLINE 결제, 회원 1의 POS 결제. 멱등 행은 세 결제 모두 `CREATE_PAYMENT`·`CANCEL_PAYMENT` 하나씩, 6행.
- 뒤: ONLINE 행은 `ONLINE:1`·`ONLINE:2`, POS의 두 행은 `POS`, 행 수와 `payment_id`·`idem_key`·`payload_hash`는 그대로.

`MemberIdempotencyScopeTest.migratedRowsAreReplayed`: 회원 1이 `K-F`로 결제해 FAILED, `K-P`로 결제해 PAID, `C-P`로 취소해 둔다. 세 행의 범위를 `UPDATE … SET client_scope = 'ONLINE'`로 되돌린 뒤 V13 파일의 SQL을 클래스패스에서 읽어 실행하고 세 요청을 다시 보낸다. 셋 다 기존 결제를 재생하고 `payment` 행 수와 Mock 호출 수가 늘지 않는다.

- [ ] **Step 2: 실패 확인**

Run: `./gradlew --offline :test --tests '*MemberIdempotencyScopeTest' --tests '*V13MigrationTest' --tests '*CancelCircuitTest'`
Expected: FAIL (같은 키의 두 회원이 `IDEMPOTENCY_KEY_REUSED`, V13 없음)

- [ ] **Step 3: 범위와 V13 구현**

- 두 Preparation에서 `channel().name()`으로 범위를 만드는 곳(조회와 저장 전부)을 `command.caller().idempotencyScope()`로 바꾼다. 쓰이지 않게 된 `Channel` 인자를 지운다.
- V13은 설계 5.6의 SQL 그대로이고, 머리 주석에 "적용 전에 옛 버전 앱을 모두 내린다"를 적는다.

- [ ] **Step 4: 통과 확인**

Step 2의 명령 + `--tests '*PaymentServiceIntegrationTest' --tests '*PaymentConcurrencyAcceptanceTest'`
Expected: PASS

- [ ] **Step 5: 전체 확인과 커밋**

Run: `./gradlew --offline :test` → BUILD SUCCESSFUL

```bash
git add -A src && git commit -m "멱등성 범위를 회원별로 나누고 기존 행을 옮긴다(V13)"
```

---

### Task 4: 소유권 거부와 POS 요청의 로그

설계 5.7.

**Files:**
- Create: `payment/application/CallerLog.java`
- Modify: `payment/application/{PaymentPreparation,CancelPreparation,PaymentQuery,PaymentService,CancelService}.java`
- Test: `payment/CallerLogTest.java`

**Interfaces:**
- Produces: `CallerLog`(상태 없는 도우미)
  - `static void denied(String operation, Caller caller, Long targetId)` → WARN `소유권 거부: operation={}, caller={}, targetId={}`
  - `static void posRequest(String operation, long paymentId, Caller caller, boolean started)` → 단말일 때만 INFO `POS 요청: operation={}, paymentId={}, terminalId={}, started={}`
  - `operation`은 `PAY`, `GET`, `CANCEL`

- [ ] **Step 1: 실패하는 테스트 작성**

`CallerLogTest`(`IntegrationTest` 상속, `OutputCaptureExtension`, `@MockitoSpyBean PaymentGateway`):
- `denialIsLoggedWithTarget`: 회원 2가 회원 1의 주문을 결제, 결제를 조회·취소. 각각 `operation=PAY|GET|CANCEL, caller=MEMBER:2, targetId=<주문 ID|결제 ID>`가 한 번씩.
- `missingTargetIsNotLogged`: 없는 주문·결제의 404에는 `소유권 거부`가 없다.
- `channelMismatchIsLoggedWithoutTarget`: 회원이 `channel=POS`로 결제 → `targetId=null`.
- `posRequestsRecordTerminalAndStarter` (O-9): `T-01`이 결제, `T-02`가 `C-1`로 취소, `T-01`이 `C-1`을 재생, `T-03`이 새 키로 취소. `operation=PAY` 줄은 하나이고 그 결제 ID, `T-01`, `started=true`다. `operation=CANCEL` 줄은 차례로 `T-02 started=true`, `T-01 started=false`, `T-03 started=false`.
- `posPayIsLoggedBeforeProviderCall`: 게이트웨이 스파이의 `authorize`에서 그 시점의 출력에 `operation=PAY`와 단말 ID가 이미 있음을 확인하고 예외를 던진다. 결제는 비최종으로 남는다.
- `posCancelIsLoggedBeforeProviderCall`: 게이트웨이 스파이의 `cancel`에서 그 시점의 출력에 `operation=CANCEL`과 단말 ID가 이미 있음을 확인하고 예외를 던진다. 결과는 진행 중(202에 해당하는 `IN_PROGRESS`)이다.
- `rejectedPosCancelIsLogged`: `mockGateway.armCancellationFault(extTxId, "REJECT", 0)` → 결과 `REJECTED`, 로그 있음.
- `memberRequestsAreNotLoggedAsPos`: 회원의 정상 결제·취소에는 `POS 요청`이 없다.
- `logsDoNotContainSecretsOrRawInput` (O-14): 위 상황을 HTTP로 한 번씩 보내고, 출력에 두 토큰, `orderRef`, 멱등 키가 없다.

- [ ] **Step 2: 실패 확인**

Run: `./gradlew --offline :test --tests '*CallerLogTest'`
Expected: FAIL (로그 없음)

- [ ] **Step 3: 구현**

- INFO는 `PaymentService.pay`와 `CancelService.cancel`에서 TX1이 돌아온 직후, 결제사를 부르기 전에 한 번 남긴다. `started`는 `prepared.ownedByCaller()`다.
- WARN은 404를 던지는 자리에서 남긴다. 대상이 없는 404에는 남기지 않는다.

- [ ] **Step 4: 통과 확인, 전체 확인과 커밋**

Run: `./gradlew --offline :test --tests '*CallerLogTest'` → PASS, 이어서 `./gradlew --offline :test` → BUILD SUCCESSFUL

```bash
git add -A src && git commit -m "소유권 거부와 POS 단말의 결제·취소를 로그로 남긴다"
```

---

### Task 5: 문서와 마지막 확인

설계 8장, 9장.

**Files:**
- Modify: `README.md`, `docs/spec/decisions.md`

- [ ] **Step 1: README**

- 소개에 5a 한 줄, 설계·계획 링크.
- "로컬 실행"의 앱 기동 앞에 `export PAYMENT_ONLINE_TOKEN='<충분히 긴 임의 문자열>'`과 `PAYMENT_POS_TOKEN`(서로 다른 값). 두 값이 같으면 기동하지 않고, 비우면 그 채널이 401이라는 설명.
- 새 절 "결제 API의 호출자": 세 헤더의 표, 401 조건, 남의 거래는 404, 신뢰 경계(비밀값은 앞단만 가지고, 앞단은 밖에서 온 세 헤더를 지우고 다시 채운다), POS 로그로 단말을 찾는 법.
- 결제 생성 세 예시와 취소 예시에 `-H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1'`. POS 예시 하나를 새 절에 둔다. 조회·취소 예시의 경로는 고정된 `1` 대신 `$PAYMENT_ID`로 쓰고, 결제 생성 응답의 `paymentId`를 넣으라고 적는다.
- "취소 API": `IDEMPOTENCY_KEY_REUSED` 줄을 "같은 회원(POS는 채널 전체)의 취소 키를 다른 paymentId에 사용"으로, 404 줄에 "또는 호출자의 결제가 아님", 401 줄 추가, "지금은 인증이 없어 …" 문장 삭제.
- 마이그레이션 안내에 "Phase 5a 마이그레이션(V13)": 적용 전에 옛 버전 앱을 모두 내린다. 내리지 않으면 생기는 일(설계 5.6).
- "격리(PARKED) 작업 점검 절차" 3번: `GET /v1/payments/{paymentId}`를 `SELECT status FROM payment WHERE id = <paymentId>`로.

- [ ] **Step 2: decisions.md**

- "HTTP 응답 코드"의 결제 API 표에 설계 5.8의 세 줄.
- Phase 1의 멱등성 범위와 Phase 2b의 "취소 API의 scope와 소유자 확인 부재"에 `(5a에서 해소: …)`.
- 새 절 "Phase 5a 소유권 결정 (2026-12-26)": 사용자 결정 둘(POS 호출자, 신원 방식)과 배제한 안, 검사 순서와 잠그기 전에 ID로 확인하는 이유, 404로 통일한 이유, V13, 고친 기존 테스트의 목록과 이유, 설계에 없던 것을 구현하며 정한 것, 알려진 한계와 이월(설계 9장), 전체 테스트 결과, 설계·계획·구현 리뷰 결과.

- [ ] **Step 3: README의 명령을 실제로 실행**

"로컬 실행"대로 띄우고 README에 적은 결제·조회·취소 명령을 그대로 실행한다. 기대: 회원 1의 결제 201·취소 200, `X-Member-Id: 2`로 같은 결제 조회 404, 헤더 없이 401, POS 예시 201. 이미 떠 있는 컨테이너나 볼륨에 앞선 데이터가 있으면 지우지 말고, 겹치지 않는 `orderRef`와 멱등 키로 실행한다. 조회·취소는 방금 만든 결제의 응답에 있는 `paymentId`로만 하고, 취소 뒤 그 결제가 `CANCELED`인지 조회로 확인한다. 띄운 것만 내리고 볼륨은 남긴다.

- [ ] **Step 4: 마지막 전체 확인과 커밋**

Run: `./gradlew --offline :mock-gateway:test --rerun :test --rerun`
Expected: BUILD SUCCESSFUL. 두 모듈의 `build/test-results/test/*.xml` 합계를 `decisions.md`에 적는다.

```bash
git add README.md docs && git commit -m "Phase 5a 결정 기록과 README: 결제 API의 신원 헤더, V13 안내, 운영자 점검 절차"
```

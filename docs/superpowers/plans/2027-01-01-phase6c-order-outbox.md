# Phase 6c 주문 서비스 분리와 Outbox 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 주문과 결제의 DB를 나눠도 끝난 결제와 취소가 주문에 빠짐없이 한 번만 반영되게 하고, 강제 종료와 주문 서비스 중단에서도 그런지 수치로 증명한다.

**Architecture:** 새 모듈 `order-service`가 주문을 만들고 결제 앱에 미리 등록한다. 결제 앱은 등록된 주문의 결제·취소 확정 사실을 같은 트랜잭션에 `outbox_event`로 저장하고, 전용 스레드가 HTTP로 보낸다. 주문 서비스는 `inbox_event`의 유일 제약과 순번으로 한 번만 반영한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, JPA와 JdbcTemplate, Flyway, MySQL 9.7, JUnit 6, AssertJ, Mockito, Testcontainers. 측정 도구는 Python 3 표준 라이브러리, k6, Docker Compose.

**Spec:** `docs/superpowers/specs/2027-01-01-phase6c-order-outbox-design.md`(이하 "설계"). 각 Task는 표시한 절을 함께 읽는다. `O-n`은 설계 6.1의 번호다.

## Global Constraints

- 외부 호출은 트랜잭션 밖에서 한다. 기존 잠금 순서는 그대로다. 이벤트는 기존 잠금을 모두 잡은 뒤 결제 상태를 확정하고 저장한다. 전송 작업자는 `outbox_event` 행만 잠근다.
- 이벤트는 `payment.order_registration_id`가 NULL이 아닌 결제에만, 반드시 저장한다. 종류는 `PAYMENT_PAID`와 `PAYMENT_CANCELED` 둘이다.
- 한 결제의 이벤트는 순번대로 보낸다. 앞 이벤트가 `SENT`가 아니면 뒤 이벤트를 보내지 않는다.
- 전송 결과의 기록은 모두 `state = 'PENDING' AND lease_owner = ?` 조건의 `UPDATE` 한 문장이다.
- 두 앱은 서로의 표와 코드를 참조하지 않는다. 계약은 설계 5.2와 5.5의 JSON뿐이고 공용 모듈을 만들지 않는다.
- 적용된 마이그레이션은 고치지 않는다. 결제 앱은 `V16__order_registration_and_outbox.sql`, 주문 서비스는 `V1__order.sql` 하나씩이다. 새 실행 의존성을 넣지 않는다.
- **기존 테스트의 기대값은 바꾸지 않는다.** 생성자 인자 맞추기, 초기화 목록과 허용 제약 목록에 새 항목을 더하는 것, 테스트의 설정값을 더하는 것은 된다. 그 밖의 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 로그에는 이벤트 ID, 결제 ID, 결과만 남긴다. 본문, 금액, 비밀값은 남기지 않는다.
- 저장소는 공개되어 있다. 회사 이름, 지원 관련 내용, 개인 경로, 비밀값을 넣지 않는다.
- 측정값, 계산값, 추정을 구분해 적는다. 기준을 못 채우면 기준을 바꾸지 말고 수치와 함께 보고한다. 측정하는 동안 빌드나 테스트를 돌리지 않는다. 개발용 compose의 컨테이너를 건드리지 않는다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로, Task 3·6·8의 끝에서 전체를 한 번 돌린다.

  ```bash
  # <scratchpad>/heap.init.gradle.kts : allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
  caffeinate -is ./gradlew --offline --parallel -I <scratchpad>/heap.init.gradle.kts \
    :mock-gateway:test --rerun :order-service:test --rerun :test --rerun
  ```

  약 8분 걸리므로 백그라운드로 돌린다. 세 모듈의 `build/test-results/test/*.xml`에서 `tests`·`failures`·`errors`·`skipped`를 합해 적는다. 시작 기준은 2,195건(앱 2,033, mock 162) 실패 0이다.
- 주석·커밋·문서는 한국어, 이름은 영어. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`을 붙인다. 작업은 `feature/phase6c-order-outbox` 브랜치에서 한다.

## Review Focus

설계가 직접 묻지 않지만 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 첫 결제가 실패하고 두 번째 결제가 성공한 주문: 두 번째 결제의 `PAYMENT_PAID`가 순번 1로 나가고 주문의 `paymentId`는 두 번째 것이다. (Task 5, 8)
2. 주문 서비스가 죽지 않고 느리기만 함(읽기 제한 2초 초과): 반영은 됐는데 앱은 모른다. 다시 보내 200을 받고 주문은 한 번만 바뀐다. (Task 6, 8)
3. 품목 번호에 한글, 이모지, 따옴표, 대소문자만 다른 값이 있음: 등록, 이벤트, 수신에서 같은 품목으로 맞고 `a`와 `A`를 섞지 않는다. (Task 2, 5)
4. 잘못된 설정(주소는 있는데 토큰이 빔, 기한이 묶음의 최대 전송 시간보다 짧음, 주소 끝의 `/`): 앞의 둘은 기동 실패, 마지막은 정상 동작이다. (Task 4, 6)
5. 전송 중에 앱을 정상 종료함: 5초 안에 내려가고, 못 끝낸 이벤트는 다시 띄운 뒤 나간다. (Task 6)

## File Structure

결제 앱은 `src/main/java/com/paymentlab/`, 주문 서비스는 `order-service/src/main/java/com/orderlab/` 아래다.

| 파일 | 책임 | Task |
|---|---|---|
| `settings.gradle.kts`, `order-service/build.gradle.kts`·`Dockerfile`·`application.yml`, `V1__order.sql` (새) | 모듈, 이미지, 설계 5.3의 스키마 | 1 |
| `orderlab/order/` `OrderContent`·`OrderStore`·`OrderService`·`OrderController`·`OrderView` (새) | 주문 저장, 조회, 등록 흐름 | 1 |
| `orderlab/payment/PaymentRegistrationClient` (새) | 결제의 등록 API 호출 | 1 |
| `orderlab/web/TokenInterceptor`·`WebConfig`·`Problems`·`JsonStrictnessConfig` (새) | 인증, 오류 형식, JSON 엄격함 | 1 |
| `orderlab/event/PaymentEvent`·`PaymentEventRules`·`PaymentEventService`·`PaymentEventController` (새) | 설계 5.7. 판정은 DB를 모르는 `PaymentEventRules`가 한다 | 2 |
| `V16__order_registration_and_outbox.sql`, `order/OrderStub`, `payment/domain/Payment`, `shared/logging/SqlFailureSummary` | 설계 5.4의 스키마와 등록 식별자 | 3 |
| `order/OrderRegistration`·`OrderRegistrationService`, `order/api/OrderRegistrationController`·`OrderRegistrationAuthInterceptor`·`OrderWebConfig` (새) | 설계 5.2의 등록 API | 3 |
| `payment/application/PaymentEvents` (새, 인터페이스) | 확정 지점 세 곳이 부르는 통로. `RecoveryScheduling`처럼 구현은 밖에 둔다 | 4 |
| `outbox/application/PaymentEventPayload`·`PaymentEventRecorder`, `outbox/adapter/OrderEventClient`, `outbox/OutboxProperties` (새) | 본문 만들기, 기록, HTTP 전송 | 4, 5 |
| `outbox/application/DirectDelivery` (새, Task 5에서 삭제) | 비교용 직접 전송 | 4, 5 |
| `outbox/infrastructure/OutboxStore`, `outbox/application/OutboxSender`, `outbox/worker/OutboxScheduler`·`OutboxConfig` (새) | 저장·선점·기록, 한 바퀴, 스레드 | 5, 6 |
| `ops/application/OpsOutboxService`, `ops/api/OpsOutboxController`, `ops/metrics/OutboxSnapshot` (새), `monitoring/prometheus/rules`·`tests` | 재전송 API, 지표, 알림 | 7 |
| `src/test/.../acceptance/OrderOutboxAcceptanceTest` (새), `docker-compose.yml` | 실제 두 앱 | 8 |
| `bench/payment/order_outbox.py`·`OrderProxy.java` (새), `environment.py`, `bench.py`, `test_bench.py`, `README.md` | 세 실험 | 9 |
| `docs/performance/phase6c-order-outbox.md` (새) | 조건과 결과 | 10 |
| `docs/adr/0013-outbox-http-delivery.md` (새), `docs/adr/0010-…`, `docs/adr/README.md`, `docs/spec/decisions.md`, `docs/operations.md`, `docs/test-report.md`, `README.md` | 결정과 안내 | 11 |

---

### Task 1: 주문 서비스와 등록 흐름

설계 5.1, 5.2, 5.3.

**Files:**
- Create: 파일 표의 Task 1. `build.gradle.kts`, `Dockerfile`, `application.yml`은 `mock-gateway`의 것을 따른다(jar 이름 `order-service.jar`, 포트 8070)
- Test: `order-service/src/test/java/com/orderlab/` 아래 `support/OrderIntegrationTest`(MySQL 컨테이너 하나 공유, 결제 등록 API를 흉내 내는 JDK `HttpServer`), `OrderContentTest`, `OrderApiTest`, `OrderRegistrationFlowTest`, `SchemaTest`

**Interfaces:**
- Produces:
  - 환경 변수: `ORDER_DB_URL`(기본 `jdbc:mysql://localhost:3306/order_lab?createDatabaseIfNotExist=true`), `ORDER_DB_USERNAME`, `ORDER_DB_PASSWORD`, `ORDER_CLIENT_TOKEN`, `ORDER_PAYMENT_EVENT_TOKEN`, `PAYMENT_BASE_URL`, `PAYMENT_ORDER_REGISTRATION_TOKEN`
  - `PUT /v1/orders/{channel}/{orderRef}`, `GET /v1/orders/{channel}/{orderRef}`
  - 조회와 생성의 응답: `{channel, orderRef, memberId, amount, couponDiscount, status, paymentId, canceledAmount, registered, items:[{itemRef, listAmount, productDiscount, canceled}]}`. 품목은 저장 순서
  - 결제로 보내는 요청: `PUT {PAYMENT_BASE_URL}/v1/internal/orders/{channel}/{orderRef}`, 헤더 `X-Service-Token`, 본문은 받은 내용 + `registrationId`. 연결 300ms, 읽기 2s
  - 오류는 결제 앱과 같은 `application/problem+json`에 `code` 속성
  - `V1__order.sql`: 설계 5.3 그대로. 제약 이름은 `uk_orders_channel_ref`, `uk_orders_registration`, `uk_orders_payment`, `uk_order_item_ref`, `uk_inbox_event_id (consumer, event_id)`, `uk_inbox_event_sequence (consumer, order_id, sequence)`, `chk_orders_status`. 상태 표의 네 줄은 `chk_orders_status` 하나로 표현한다

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

| 테스트 | 기대 |
|---|---|
| `OrderContentTest` | 설계 5.2 검증의 각 줄. 형식은 400, 합계는 422. 할인 후 합이 `Long.MAX_VALUE + 1`이면 422. 품목 없이 쿠폰이 1원이면 422 |
| `OrderContentTest.sameContentIgnoresItemOrder` | 품목 순서가 달라도 같은 내용, `itemRef`의 대소문자가 다르면 다른 내용 |
| `OrderApiTest` | 알 수 없는 필드, `85000.5`, `"85000"`, 중복 키, 품목 101개는 400. 없는 주문의 `GET`은 404 |
| `OrderApiTest.tokens` (O-15) | 비밀값이 없음, 틀림, 헤더 둘, 이벤트용 비밀값은 모두 401 |
| `OrderRegistrationFlowTest.createsAndRegisters` | 201, 결제에 간 본문에 UUID `registrationId`, `registered: true` |
| `…lostResponseThenRetry` (O-13) | 첫 호출은 응답 없음 → 503 `PAYMENT_REGISTRATION_PENDING`, 주문은 남음. 같은 요청 → 200, **같은** `registrationId`로 한 번 더 호출 |
| `…alreadyRegisteredDoesNotCallAgain` | 200, 결제 호출 수는 그대로 |
| `…rejectedByPayment` | 결제가 409·400·422 → 409 `REGISTRATION_REJECTED`, `registered: false`. 결제가 401·500 → 503 |
| `…concurrentSameRef` (O-14) | 같은 내용 동시 10건: 201은 하나, 나머지는 200. 주문 1건, `registrationId` 하나 |
| `…differentContent` | 409 `ORDER_CONFLICT`, 저장된 내용은 그대로 |
| `…eventBeforeRegistrationResponse` (O-13) | 등록 응답을 붙든 사이 SQL로 주문을 `PAID`, 순번 1, `registered_at` 있음으로 바꾸고 응답을 풀면, `PAID`와 그 시각이 그대로다 |
| `SchemaTest` | 상태 표에 어긋나는 행 네 가지가 `chk_orders_status`로 거부된다 |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :order-service:test` Expected: 컴파일 실패
- [ ] **Step 3: 구현한다.**
  - `record OrderContent(long memberId, long amount, long couponDiscount, List<Item> items)`와 `static OrderContent parse(byte[] body, JsonMapper)`. 검증과 비교(`sameAs`)를 여기에 둔다
  - `OrderService.place(Channel, String orderRef, OrderContent): PlaceResult(OrderView, boolean created)`. 상위 트랜잭션 없이 저장 TX → 호출 → 갱신 TX로 나눈다
  - 등록 완료 갱신은 `UPDATE orders SET registered_at = ? WHERE id = ? AND registered_at IS NULL` 한 문장이다
  - 저장 TX가 `uk_orders_channel_ref`로 실패하면 새 TX에서 읽어 비교한다. 진 쪽도 아직 `registered_at`이 없으면 등록을 부른다. 등록 API가 멱등이라 겹쳐도 된다
- [ ] **Step 4: 통과를 확인한다.** Run: `./gradlew --offline :order-service:test` Expected: 모두 통과
- [ ] **Step 5: 커밋** `feat: 주문 서비스를 만들고 결제할 주문을 등록한다`

---

### Task 2: 주문 서비스의 이벤트 수신

설계 5.5의 JSON, 5.7.

**Files:**
- Create: `orderlab/event/` 네 파일
- Test: `event/PaymentEventRulesTest`, `event/PaymentEventApiTest`

**Interfaces:**
- Consumes: Task 1의 스키마, `TokenInterceptor`, `OrderIntegrationTest`
- Produces:
  - `POST /v1/payment-events`, `X-Service-Token` = `ORDER_PAYMENT_EVENT_TOKEN`. 반영과 중복 모두 200 빈 본문
  - 오류 코드: 400 `INVALID_EVENT`, 404 `ORDER_NOT_FOUND`, 409 `SEQUENCE_GAP`, 422 `EVENT_REJECTED`
  - `inbox_event.received_at`은 주문 서비스의 시계다(Task 9가 반영 지연을 잴 때 쓴다)

- [ ] **Step 1: 실패하는 테스트를 쓴다.** `PaymentEventRulesTest`는 DB 없이 O-12의 각 줄을 확인한다. 기준 주문은 금액 85,000원, 품목 A·B, 첫 취소는 B(카드 26,000, 포인트 8,000, 누적 34,000)다.

| 테스트 | 기대 |
|---|---|
| `paidThenPartialThenFull` | `PAID` → `PARTIALLY_CANCELED`(34,000) → `CANCELED`(85,000) |
| `rejects` (매개변수) | 422: 금액 다름, 다른 `registrationId`, 결제 전 취소, 다른 `paymentId`, 카드 −1,000·포인트 2,000, 둘 다 0, 누적액 불일치, 누적액 초과, 중복 품목, 모르는 품목, 이미 취소한 품목, 전액인데 품목이 남음, 품목은 끝났는데 금액이 남음, 품목 있는 주문에 빈 목록, 품목 없는 주문의 일부 취소, 이미 `PAID`인 주문에 순번 2의 `PAYMENT_PAID` |
| `zeroWonItemIncludedInLastCancel` | 0원 품목까지 담은 마지막 취소는 `CANCELED` |
| `sequence` | 마지막 + 2는 409, 지난 순번에 다른 ID는 422 |

`PaymentEventApiTest`는 실제 DB로 확인한다.

| 테스트 | 기대 |
|---|---|
| `duplicateIsAppliedOnce` (O-11) | 같은 이벤트 동시 20건 모두 200, `inbox_event` 1행, `last_sequence` 1 |
| `sameIdDifferentBody` (O-12) | 공백 하나만 달라도 422, 주문은 그대로 |
| `sameIdOrPaymentOnOtherOrder` (O-12) | 두 주문에 같은 `event_id`를 동시에, 같은 `paymentId`를 동시에: 하나는 200, 하나는 422이고 진 주문은 그대로 |
| `paidFillsRegisteredAt` (O-13) | `registered_at`이 NULL이던 주문이 채워진다 |
| `itemRefsAreExact` | `가"😀`, `a`, `A`가 있는 주문에서 `a`만 취소하면 `a`만 취소된다 |
| `tokens` (O-15) | 비밀값 없음, 틀림, 헤더 둘, 설정이 빔, 앞단용·등록용 비밀값은 모두 401이고 주문은 그대로 |
| `paidAfterLostRegistrationResponse` (O-13) | 등록의 응답만 유실된 주문에 **그때 결제로 보낸** `registrationId`로 이벤트를 보내면 `PAID`. 이어서 같은 주문을 다시 `PUT`하면 200이고 등록을 다시 부르지 않으며 `PAID`가 그대로다 |
| `malformed` | 빈 본문, 배열, 모르는 `type`, `cancel` 없는 `PAYMENT_CANCELED`, `cancel`이 있는 `PAYMENT_PAID`는 400 |
| `failureRollsBackInbox` | 주문 변경이 실패하면 `inbox_event`도 남지 않고 같은 이벤트를 다시 보내면 반영된다 |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :order-service:test --tests 'com.orderlab.event.*'`
- [ ] **Step 3: 구현한다.**
  - 컨트롤러는 본문을 `byte[]`로 받아 SHA-256을 구한 뒤 해석한다. 해석한 값을 다시 직렬화해 비교하지 않는다
  - `PaymentEventRules.decide(OrderState order, PaymentEvent event): Decision`. `Decision`은 `Apply(newStatus, canceledAmount, itemRefs)`, `Gap`, `Reject(reason)`의 sealed interface다
  - `PaymentEventService.receive(PaymentEvent, byte[] sha256)`는 `READ_COMMITTED` 한 트랜잭션이다. 주문 행 `FOR UPDATE` → 등록 식별자 → 같은 이벤트 조회 → 판정 → 저장 순서다. `DuplicateKeyException`은 트랜잭션 밖에서 422로 바꾼다
- [ ] **Step 4: 통과를 확인한다.** Run: `./gradlew --offline :order-service:test`
- [ ] **Step 5: 커밋** `feat: 주문 서비스가 결제 이벤트를 한 번만 반영한다`

---

### Task 3: 결제 앱의 스키마와 주문 등록 API

설계 5.2의 등록 API, 5.4.

**Files:**
- Create: `V16__order_registration_and_outbox.sql`, `order/OrderRegistration.java`·`OrderRegistrationService.java`, `order/api/` 세 파일
- Modify: `order/OrderStub.java`, `payment/domain/Payment.java`, `payment/application/PaymentPreparation.java`(`startPayment`), `shared/logging/SqlFailureSummary.java`, `application.yml`, `support/IntegrationTest.java`(삭제 순서: `outbox_event`는 `payment_cancel` 앞)
- Test: `payment/infrastructure/V16MigrationTest`, `order/api/OrderRegistrationApiTest`, `payment/infrastructure/SchemaConstraintTest`

**Interfaces:**
- Produces:
  - `PUT /v1/internal/orders/{channel}/{orderRef}`. 설정 `payment.order.registration-token: ${PAYMENT_ORDER_REGISTRATION_TOKEN:}`
  - `OrderStub.registrationId(): String`, `Payment.orderRegistrationId(): String`(둘 다 NULL 가능). `Payment.start`는 등록 식별자를 받는 것을 하나 더 만들고, 지금 것은 NULL로 넘긴다
  - 테스트 도우미(뒤 Task가 쓴다). 기존 도우미의 동작은 바꾸지 않는다
    - `TestOrders.register(OrderStub order): String`. 이미 만든 주문에 `registration_id`를 SQL로 채우고 그 값을 돌려준다. 품목이 있든 없든 쓴다. 결제를 시작하기 전에 불러야 결제로 복사된다
    - `PartialCancelScenarios`에서 주문을 만드는 줄을 `protected OrderStub newOrder(String orderRef, long coupon, QuoteItem... items)`로 뺀다. 기본은 지금 동작이고, 이벤트를 보는 테스트가 재정의해 `register`까지 한다
  - V16의 결과를 정하는 부분

```sql
ALTER TABLE orders
    ADD COLUMN registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT uk_orders_registration UNIQUE (registration_id);
ALTER TABLE payment
    ADD COLUMN order_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL;

-- outbox_event의 제약. 열은 설계 5.4
CONSTRAINT uk_outbox_event_id UNIQUE (event_id),
CONSTRAINT uk_outbox_event_sequence UNIQUE (payment_id, sequence),
CONSTRAINT uk_outbox_event_cancel UNIQUE (cancel_id),
CONSTRAINT chk_outbox_event_type CHECK (event_type IN ('PAYMENT_PAID', 'PAYMENT_CANCELED')),
CONSTRAINT chk_outbox_event_sequence CHECK (sequence >= 1 AND (sequence = 1) = (event_type = 'PAYMENT_PAID')),
CONSTRAINT chk_outbox_event_cancel CHECK ((event_type = 'PAYMENT_CANCELED') = (cancel_id IS NOT NULL)),
CONSTRAINT chk_outbox_event_state CHECK (state IN ('PENDING', 'SENT', 'PARKED')),
CONSTRAINT chk_outbox_event_sent_at CHECK ((state = 'SENT') = (sent_at IS NOT NULL)),
INDEX idx_outbox_event_due (state, next_attempt_at, id)
```

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

| 테스트 | 기대 |
|---|---|
| `V16MigrationTest` (O-18) | V15까지 적용하고 주문·결제·취소를 넣은 DB에 적용: 두 열은 NULL, 다른 열은 그대로, `outbox_event` 0행 |
| `SchemaConstraintTest` | 위 제약마다 어긴 행이 그 이름으로 거부된다. 특히 순번 1의 취소, 순번 2의 `PAYMENT_PAID`, 모르는 유형 |
| `OrderRegistrationApiTest.registers` | 201, `orders`와 `order_item` 저장. 그 주문으로 결제하면 `payment.order_registration_id`가 같다 |
| `…sameContent` | 품목 순서를 바꿔 다시 보내도 200. 결제가 끝난 뒤에도 200이고 행은 그대로 |
| `…conflicts` | `registrationId`·회원·금액·쿠폰·품목이 하나라도 다르면 409 `ORDER_CONFLICT`. SQL로 넣은 기존 주문과 같은 번호도 409 |
| `…concurrent` (O-14) | 같은 내용 동시 10건: 201 하나, 200 아홉 |
| `…validation` | Task 1 `OrderContentTest`와 같은 입력에 같은 코드. `registrationId`가 UUID 형식이 아니면 400 |
| `…tokens` (O-15) | 비밀값 없음, 틀림, 헤더 둘, 설정이 빔은 401. 결제 API의 채널 비밀값으로도 401 |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :test --tests '*V16MigrationTest' --tests '*OrderRegistrationApiTest' --tests '*SchemaConstraintTest'`
- [ ] **Step 3: 구현한다.** 등록 TX가 유일 제약에서 지면 새 TX에서 읽어 비교한다. 다른 제약 위반은 그대로 던진다. 새 제약 이름을 `SqlFailureSummary.ALLOWED_CONSTRAINTS`에 넣는다.
- [ ] **Step 4: 통과를 확인하고 전체 테스트를 돌린다.** Expected: 세 모듈 실패 0. 기존 기대값 변경 없음
- [ ] **Step 5: 커밋** `feat: 결제 앱이 주문 서비스의 주문을 등록받는다`

---

### Task 4: 확정 지점과 비교용 직접 전송

설계 5.5, 6.2. 이 Task의 커밋이 비교 대상인 "직접 전송"이다. Task 5에서 Outbox로 바꾼다.

**Files:**
- Create: `payment/application/PaymentEvents.java`, `outbox/OutboxProperties.java`, `outbox/application/PaymentEventPayload.java`·`DirectDelivery.java`, `outbox/adapter/OrderEventClient.java`
- Modify: `payment/application/AttemptResultApplier.java`(`approve`), `PaymentPreparation.java`(`payWithPointsOnly`), `CancelFinalizer.java`(`complete`), `payment/infrastructure/PaymentCancelItemRepository.java`, `application.yml`
- Test: `outbox/PaymentEventPayloadTest`, `outbox/OrderEventClientTest`, `outbox/DirectDeliveryTest`, `support/FakeOrderService`(JDK `HttpServer`. 받은 본문 기록, 응답 코드·지연·연결 끊기 지정)

**Interfaces:**
- Consumes: Task 3의 `Payment.orderRegistrationId()`, `TestOrders.register`, `PartialCancelScenarios.newOrder`
- Produces:

```java
/** 확정 사실을 밖에 알리는 통로. 호출자가 Payment를 잠근 트랜잭션에서, 상태를 확정한 직후에 부른다. */
public interface PaymentEvents {
    void paid(Payment payment, Instant now);
    /** @param canceledTotal 이번 취소까지 모든 Leg의 누적 취소액 */
    void canceled(Payment payment, PaymentCancel cancel, Money canceledTotal, Instant now);
}
```

  - `PaymentEventPayload.paid(String eventId, Payment, Instant): String`, `canceled(String eventId, int sequence, Payment, PaymentCancel, Money canceledTotal, List<String> itemRefs, Instant): String`. 설계 5.5의 JSON. 열 순서가 고정된 record를 직렬화한다
  - `OrderEventClient.send(String payload): SendResult`. `record SendResult(Kind kind, String detail)`, `Kind { ACCEPTED, REJECTED, UNAVAILABLE }`. 2xx, 400·404·409·422, 그 밖에 각각 해당한다. `detail`은 `HTTP_422`, `TIMEOUT`, `CONNECT_FAILED`처럼 32자 이하이고 응답 본문을 담지 않는다. 예외를 던지지 않는다. 리다이렉트는 따르지 않는다
  - `OutboxProperties`(`payment.outbox`): `orderServiceUrl`, `orderServiceToken`, `connectTimeout`, `readTimeout`. 환경 변수는 `PAYMENT_ORDER_SERVICE_URL`, `ORDER_PAYMENT_EVENT_TOKEN`. 주소가 있는데 토큰이 비면 기동 실패. 주소 끝의 `/`는 뗀다. `toString`은 토큰을 가린다
  - `boolean OutboxProperties.enabled()`. 주소가 비어 있지 않은지다. `application.yml`에 빈 기본값이 있으므로 `@ConditionalOnProperty`로 판단하면 항상 켜진다

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

| 테스트 | 기대 |
|---|---|
| `PaymentEventPayloadTest` | 설계 5.5의 예와 같은 JSON. `PAYMENT_PAID`에 `cancel` 없음. 시각은 마이크로초까지. `가"😀`가 그대로 왕복한다 |
| `OrderEventClientTest` | 200, 302, 400, 401, 404, 409, 422, 500, 연결 거부, 읽기 시간 초과, 중간에 끊김의 `SendResult`. 비밀값 헤더와 경로 `/v1/payment-events` |
| `DirectDeliveryTest` | 등록된 주문의 결제와 취소가 커밋 뒤 한 번씩 전송, 순번은 1, 2, 3. 거절된 취소가 사이에 있어도 순번이 이어진다. 등록되지 않은 주문은 전송 0. 500을 받으면 다시 보내지 않고 결제 응답은 201 |
| 설정 | 주소만 있고 토큰이 비면 기동 실패. 주소가 `…:8070/`여도 경로에 `//`가 없다 |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :test --tests 'com.paymentlab.outbox.*'`
- [ ] **Step 3: 구현한다.** `DirectDelivery implements PaymentEvents`는 `Propagation.MANDATORY`다. 본문을 만들고 `TransactionSynchronization.afterCommit`에서 한 번 보낸다. 취소의 순번은 그 결제의 `COMPLETED` 취소 수(이번 건 포함) + 1이다. 이번 취소의 완료는 아직 영속 객체에만 있을 수 있으므로 세기 전에 `EntityManager.flush()`를 부른다. `itemRefs`는 취소 품목을 확정본의 품목과 이어 확정본 줄의 ID 순으로 읽는다.
- [ ] **Step 4: 통과를 확인한다.** Run: `./gradlew --offline :test --tests 'com.paymentlab.outbox.*' --tests 'com.paymentlab.payment.*' --tests 'com.paymentlab.recovery.*'`
- [ ] **Step 5: 커밋하고 비교용 jar를 남긴다.** `feat: 결제 확정을 커밋 뒤 주문 서비스에 직접 알린다(비교용)`

```bash
./gradlew --offline :bootJar
cp build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/direct.jar
git rev-parse HEAD > bench/payment/work/direct.jar.commit
```

---

### Task 5: Outbox 저장

설계 5.4, 5.5.

**Files:**
- Create: `outbox/application/PaymentEventRecorder.java`, `outbox/infrastructure/OutboxStore.java`
- Delete: `outbox/application/DirectDelivery.java`, `DirectDeliveryTest`
- Test: `outbox/PaymentEventRecorderTest`(`PartialCancelScenarios`를 쓴다)

**Interfaces:**
- Consumes: Task 4의 `PaymentEvents`, `PaymentEventPayload`
- Produces:
  - `PaymentEventRecorder implements PaymentEvents`, `Propagation.MANDATORY`
  - `OutboxStore`(JdbcTemplate): `int lastSequence(long paymentId)`(없으면 0), `void insert(NewEvent)`. 새 행은 `PENDING`, `next_attempt_at = created_at = now`, `attempt_count = 0`
  - 조회·수정용 SQL은 모두 `OutboxStore`에 둔다

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

| 테스트 | 기대 |
|---|---|
| `paidPaths` (O-1) | 요청 승인, 우회 뒤 승인, 복구의 승인, 포인트 단독: 각각 1행, 순번 1, 본문의 금액과 주문 |
| `cancelPaths` (O-2) | 요청 취소, 복구의 취소, 카드 몫 0원, 품목 없는 전액: 취소 건마다 1행. `itemRefs`, 카드·포인트, `canceledTotal`이 취소 건과 같다. 마지막 취소에는 0원 품목도 있다 |
| `noEvent` (O-3) | 설계 O-3의 각 경우 0행. V16 전 결제는 `order_registration_id`를 NULL로 바꿔 만든다 |
| `insertFailureRollsBack` (O-4) | 저장이 실패하게 하면 결제사를 부른 승인·취소는 확정되지 않고, 고친 뒤 복구가 확정하며 1행. 포인트 단독과 카드 몫 0원 취소는 아무 행도 남지 않고 같은 키로 다시 요청하면 성공 |
| `cancelWithoutPaidEventFails` | `PAYMENT_PAID` 행을 지우고 취소하면 `chk_outbox_event_sequence`로 확정이 롤백된다 |
| `secondPaymentAfterFailure` | 첫 결제 실패 뒤 둘째 성공: 둘째 결제의 1행뿐, 순번 1. 주문 쪽은 Task 8에서 본다 |
| `outsideTransaction` | 트랜잭션 없이 부르면 `IllegalTransactionStateException` |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :test --tests '*PaymentEventRecorderTest'`
- [ ] **Step 3: 구현하고 `DirectDelivery`를 지운다.** 순번은 `lastSequence + 1`이다. 취소인데 마지막 순번이 0이면 1이 되어 CHECK에 걸리므로 따로 검사하지 않는다.
- [ ] **Step 4: 통과를 확인한다.** Run: `./gradlew --offline :test --tests 'com.paymentlab.outbox.*' --tests 'com.paymentlab.payment.*' --tests 'com.paymentlab.recovery.*' --tests 'com.paymentlab.point.*'`
- [ ] **Step 5: 커밋** `feat: 결제와 취소의 확정을 같은 트랜잭션에 이벤트로 저장한다`

---

### Task 6: 전송 작업자

설계 5.6.

**Files:**
- Create: `outbox/application/OutboxSender.java`, `outbox/worker/OutboxScheduler.java`·`OutboxConfig.java`
- Modify: `outbox/OutboxProperties.java`, `outbox/infrastructure/OutboxStore.java`, `application.yml`
- Test: `outbox/OutboxClaimTest`, `OutboxSenderTest`, `OutboxSchedulerTest`, `OutboxPropertiesTest`

**Interfaces:**
- Consumes: Task 4의 `OrderEventClient`, `SendResult`, `FakeOrderService`. Task 5의 `OutboxStore`
- Produces:
  - 설정은 설계 5.6의 표. 기동 검사: `senders` 1~8, `batch-size` 1~10, `lease > batch-size × (connect + read)`
  - `OutboxStore.claim(String owner, Instant now, Duration lease, int limit): List<ClaimedEvent>`, `record ClaimedEvent(long id, String eventId, long paymentId, String payload, int attemptCount, Instant leaseUntil)`
  - `OutboxStore.markSent(long id, String owner, Instant now)`, `park(long id, String owner, String result)`, `reschedule(long id, String owner, String result, Instant nextAttemptAt)`, `release(List<Long> ids, String owner)`. 바뀐 행 수를 돌려준다
  - `OutboxSender.runOnce(): RunResult`, `enum RunResult { IDLE, MORE, UNAVAILABLE }`. 스레드를 모른다
  - 계수기 `payment.outbox.sends{result="SENT"|"PARKED"|"RETRY"}`
  - `payment.outbox.sender-enabled`(기본 `true`). `payment.recovery.enabled`처럼 테스트가 배경 전송을 끄고 `runOnce`를 직접 부를 때 쓴다. `OutboxSender` 빈은 `enabled()`이면 남는다
  - `OutboxScheduler`는 `enabled()`이고 `sender-enabled`일 때만 빈으로 등록한다. 스레드 이름 `outbox-1`…

후보 조회의 조건. 커서는 `RecoveryTaskRepository.findDueCandidates`의 방식이다.

```sql
SELECT e.id, e.next_attempt_at FROM outbox_event e
WHERE e.state = 'PENDING' AND e.next_attempt_at <= :now
  AND (e.lease_until IS NULL OR e.lease_until < :now)
  AND NOT EXISTS (SELECT 1 FROM outbox_event p
                  WHERE p.payment_id = e.payment_id AND p.sequence < e.sequence AND p.state <> 'SENT')
ORDER BY e.next_attempt_at, e.id LIMIT :limit
```

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

| 테스트 | 기대 |
|---|---|
| `OutboxClaimTest.concurrentClaims` (O-5) | 결제 50건 × 이벤트 3건, 스레드 8개: 같은 이벤트를 둘이 선점하지 않는다. 한 선점에 같은 결제는 한 건 |
| `…blockedEventsDoNotStarveOthers` (O-8) | 앞 이벤트가 `PARKED`인 결제 25건의 뒤 이벤트가 앞자리에 있어도, `batch-size` 10의 첫 선점이 정상 결제를 가져온다 |
| `…lockedRowsAreSkipped` | 다른 연결이 앞 10건을 잠그고 있으면 그 뒤를 가져온다 |
| `…usesIndex` | 밀린 1만 건에서 `EXPLAIN`이 `idx_outbox_event_due`와 `uk_outbox_event_sequence`를 쓴다. 전체 훑기 없음 |
| `OutboxSenderTest.sendsInOrder` (O-5) | 결제마다 1, 2, 3 순서로 도착 |
| `…lostResponse` (O-6), `…slowOrderService` | 반영 뒤 끊김, 2초 초과: 다시 보내 `SENT`. 두 본문은 바이트까지 같다 |
| `…lateResultsAreIgnored` (O-7) | 선점이 넘어간 뒤 첫 작업자의 성공·실패·선점 풀기는 바뀐 행 0. `SENT` 뒤의 실패도 0 |
| `…databaseErrorIsRetried` (O-7a) | 선점이나 기록에서 예외가 나도 다음 바퀴가 돌고, 선점 만료 뒤 `SENT` |
| `…rejectedIsParked` | 400·404·409·422 → `PARKED`, `last_result` 기록, 같은 결제의 뒤 이벤트는 나가지 않음 |
| `…unavailableStopsBatch` | 첫 건에서 500이면 나머지는 보내지 않고 선점이 풀린다. 나머지의 시각과 횟수는 그대로. 결과는 `UNAVAILABLE` |
| `…poisonDoesNotBlock` (O-9) | 한 이벤트만 계속 500: 시계를 옮기며 돌리면 다른 결제 20건은 모두 `SENT` |
| `…backoff` | 1, 2, 3, 4, 5번째 실패 뒤 1, 5, 15, 30, 30초 |
| `…expiredLeaseStopsBatch` | 묶음 도중 기한이 지나면 더 보내지 않는다 |
| `OutboxSchedulerTest` | `UNAVAILABLE`이면 `pause-on-failure` 동안 쉬고, `MORE`면 쉬지 않는다. 예외가 나도 계속 돈다. `stop()`은 5초 안에 끝나고 다시 `start()`할 수 있다. 전송 도중 멈춰 선점이 남은 이벤트는 기한이 지난 뒤 다시 나가 `SENT`가 된다 |
| `OutboxPropertiesTest`, 빈 등록 (O-16) | 범위 밖과 짧은 `lease`는 기동 실패. 주소가 비면 스케줄러 빈이 없고 이벤트 저장은 된다 |

- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :test --tests 'com.paymentlab.outbox.*'`
- [ ] **Step 3: 구현한다.** 선점은 `READ_COMMITTED`다. 후보 ID를 `FOR UPDATE SKIP LOCKED`로 잠그며 위 조건을 다시 보고, 모자라면 그 뒤의 후보를 더 읽는다. `owner`는 선점할 때마다 새 UUID다. 스레드의 시작과 종료는 `RecoveryScheduler`를 따른다.
- [ ] **Step 4: 통과를 확인하고 전체 테스트를 돌린다.** Expected: 세 모듈 실패 0
- [ ] **Step 5: 커밋** `feat: 저장한 결제 이벤트를 순서대로 주문 서비스에 보낸다`

---

### Task 7: 재전송 API, 지표, 알림

설계 5.8.

**Files:**
- Create: `ops/application/OpsOutboxService.java`·`OutboxEventView.java`, `ops/api/OpsOutboxController.java`, `ops/metrics/OutboxSnapshot.java`
- Modify: `ops/application/OpsErrorCode.java`, `ops/api/OpsProblems.java`, `ops/domain`의 `OpsAuditLog`(상수), `OutboxStore`, `monitoring/prometheus/rules/payment-lab.rules.yml`, `monitoring/prometheus/tests/payment-lab.test.yml`
- Test: `ops/api/OpsOutboxApiTest`, `ops/metrics/OutboxSnapshotTest`, `MonitoringNamesTest`

**Interfaces:**
- Produces:
  - `POST /v1/ops/outbox-events/{id}/retry` → 200 `{id, eventId, paymentId, sequence, type, state, attemptCount, lastResult, createdAt, sentAt}`. 없으면 404 `OUTBOX_EVENT_NOT_FOUND`, `PENDING`이면 409 `OUTBOX_EVENT_PENDING`
  - 바꾸는 값: `state = 'PENDING'`, `next_attempt_at = now`, `attempt_count = 0`, 선점과 `sent_at`은 NULL. 같은 트랜잭션에 감사 로그 `RETRY_OUTBOX_EVENT`, 대상 `OUTBOX_EVENT`
  - 지표 `payment.outbox.events{state="PENDING"|"PARKED"}`, `payment.outbox.oldest.pending.age`(초). 묶음 이름 `outbox`, `FAST`. `enabled()`일 때만 등록한다
  - 알림 `OutboxStuck`: `max(payment_outbox_oldest_pending_age_seconds) > 300`, `for: 1m`, critical. `OutboxParked`: `max(payment_outbox_events{state="PARKED"}) > 0`, warning. 규칙 파일 머리 주석의 "실측하지 않은 것"의 수도 맞춘다

- [ ] **Step 1: 실패하는 테스트를 쓴다.** `OpsOutboxApiTest`: `PARKED`와 `SENT`의 재전송, 404, 409, 감사 로그 1행, 거절된 호출은 감사 로그 0행, 비밀값 없으면 401. 격리된 1을 재전송하면 1, 2 순서로 나간다(O-8). `SENT`를 재전송한 뒤 옛 작업자의 `markSent`는 바뀐 행 0이고 실제로 다시 보낸다(O-7b). `OutboxSnapshotTest`: 행이 없으면 0, 상태별 수와 가장 오래된 나이, 주소가 비면 지표가 없다.
- [ ] **Step 2: 실패를 확인한다.** Run: `./gradlew --offline :test --tests '*OpsOutboxApiTest' --tests 'com.paymentlab.ops.metrics.*'`
- [ ] **Step 3: 구현하고 통과를 확인한다.** 알림은 `AlertRulesTest`가 `promtool`로 규칙과 규칙 테스트를 함께 검사한다. `MonitoringNamesTest`는 규칙의 지표가 실제 수집 결과에 모두 있는지 보므로, 그 테스트에 주문 서비스 주소와 토큰, `sender-enabled=false`를 설정하고 지금 다른 집계를 갱신하는 자리에서 새 묶음도 갱신한다.
- [ ] **Step 4: 커밋** `feat: 격리된 결제 이벤트를 다시 보내고 적체를 알린다`

---

### Task 8: 실제 두 앱으로 확인

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/OrderOutboxAcceptanceTest.java`, `support/OrderServiceContainer.java`·`OrderServiceRelay.java`
- Modify: `build.gradle.kts`(`dependsOn(":order-service:bootJar")`, `systemProperty("orderservice.dir", …)`), `docker-compose.yml`(`order-service`, 포트 8070, `ORDER_DB_*`는 Mock처럼 root)

**Interfaces:**
- Consumes: 모든 앞 Task
- Produces: `OrderServiceContainer`는 이 테스트가 처음 쓸 때만 띄운다. 다른 통합 테스트는 컨테이너를 더 띄우지 않는다

**주소와 기동 순서.** 두 앱이 서로의 포트를 알아야 하므로 결제 앱과 주문 서비스 사이에 테스트가 가진 전달 서버를 둔다.

1. `support/OrderServiceRelay`(JDK `HttpServer`, 빈 포트)를 먼저 띄우고 그 주소를 `payment.outbox.order-service-url`로 준다. `sender-enabled=false`다
2. 결제 앱이 실제 포트로 뜬다
3. `Testcontainers.exposeHostPorts(결제 포트)` 뒤 주문 서비스 컨테이너를 띄운다. `PAYMENT_BASE_URL`은 `http://host.testcontainers.internal:<결제 포트>`다. 전달 서버의 대상을 이 컨테이너로 정한다
4. 주문 서비스를 다시 띄울 때는 같은 `order_lab`으로 새 컨테이너를 만들고 대상을 바꾼다. 대상이 없으면 전달 서버는 연결을 끊는다

전달 서버는 "전달한 뒤 응답을 버리기"를 한 번 예약할 수 있다.

- [ ] **Step 1: 테스트를 쓴다.** 이벤트 전송은 `OutboxSender.runOnce`를 직접 부른다.

| 테스트 | 기대 |
|---|---|
| `orderFollowsPayment` (O-17) | 주문 API로 만들고 결제, B 취소, 남은 것 취소: `PAID` → `PARTIALLY_CANCELED`(34,000) → `CANCELED`(85,000), 품목 표시까지 |
| `lostResponseIsAppliedOnce` (O-6) | 반영한 뒤 응답을 버림: 다시 보내 `SENT`. 주문의 누적액과 `last_sequence`는 한 번만 바뀌고 `inbox_event` 1행 |
| `leaseTakenOverIsAppliedOnce` (O-7) | 첫 작업자가 전송한 채 선점이 넘어가고 둘째가 다시 보냄: 둘째가 `SENT`로 적고 주문은 한 번만 바뀐다. 첫 작업자의 늦은 기록은 무시 |
| `secondPaymentAfterFailure` | 첫 결제 실패 뒤 둘째 성공: 주문의 `paymentId`는 둘째 |
| `paymentContinuesWhileOrderServiceIsDown` (O-10) | 컨테이너를 멈춰도 결제와 취소는 201, 200. 다시 띄우면 모두 반영 |
| `restoredOrderDatabase` (O-16a) | 주문 DB에서 순번 1의 반영을 지우면 2는 `PARKED`(`HTTP_409`). 1을 재전송하고 2를 재시도하면 `PARTIALLY_CANCELED` |
| `conflictingLegacyOrder` (O-14) | SQL로 넣은 주문과 같은 번호: 주문 API는 409. 그 번호로 결제해도 주문 서비스의 주문은 `PAYMENT_PENDING`, 이벤트 0행 |

- [ ] **Step 2: 통과를 확인하고 전체 테스트를 돌린다.** 여기서 실패하면 두 앱의 계약이 어긋난 것이다. 설계를 기준으로 틀린 쪽을 고친다. Expected: 세 모듈 실패 0. 합계를 적어 둔다
- [ ] **Step 3: 새 볼륨의 별도 compose 프로젝트 이름으로 `docker-compose.yml`이 뜨는지 본다.** 개발용 컨테이너가 떠 있으면 포트가 겹치므로 `docker compose config`까지만 확인하고 그렇게 적는다.
- [ ] **Step 4: 커밋** `test: 주문 서비스와 결제 앱을 함께 띄워 확인한다`

---

### Task 9: 실험 도구

설계 6.3, 6.4, 6.5.

**Files:**
- Create: `bench/payment/order_outbox.py`, `bench/payment/OrderProxy.java`
- Modify: `environment.py`, `bench.py`, `cancel_kill.py`(아래의 나눔만), `test_bench.py`, `README.md`

**Interfaces:**
- Consumes: `cancel_kill`의 `order`, `earn_points`, `pay`, `arm_delays`, `Client`, `mock_faults`, `audit`, `CRITERIA`, `verdict`
- Produces:
  - 명령. 모두 `--jar`, `--order-jar`, `--label`을 받는다
    - `outbox-kill --mode direct|outbox`
    - `order-outage --mode direct|outbox`
    - `order-cost --mode before|outbox`
  - `environment.OrderApp`: 포트 18070, DB `order_lab`(13306, root), 등록 대상은 결제 앱(18080). `App`과 같은 `start`·`kill`·`stop`. 준비 확인은 `GET /v1/orders/ONLINE/none`에 아무 응답이나 오는 것
  - `environment.reset_order_database()`: `order_lab`을 지운다. 새 명령은 지금의 `reset_databases()`(`payment_lab`을 새로 만든다) 뒤에 부른다
  - `OrderProxy.java <포트> <대상> <응답 지연 ms> <기록 파일>`: 본문의 `eventId`마다 `{eventId, receivedAt, answeredAt, status, returnedAt}`을 마이크로초 에포크로 한 줄씩, 값이 생길 때마다 바로 남긴다. `Content-Type`과 `X-Service-Token`을 전달한다. 지금의 `Proxy.java`는 고치지 않는다
  - `experiment`를 나눈다: 주문 만들기(`seed`), `SIGKILL` 직전(`before_kill`), 프로세스가 끝난 뒤 다시 띄우기 전(`while_down`) 훅을 인자로 받게 하고 기본값은 지금 동작이다. `cancel-kill`의 동작과 결과 형식은 바뀌지 않는다

**판정 함수는 DB와 프로세스를 모르게 두고 `test_bench.py`로 확인한다.**

| 함수 | 확인할 것 |
|---|---|
| `kill_states(pending_ids, proxy_log, kill_at)` | 설계 6.3의 두 상태의 건수. 죽인 뒤에 답한 것, 2xx가 아닌 답은 "반영 뒤"에 세지 않는다. 프록시가 받은 것은 "전송 전"에 세지 않는다 |
| `outbox_verdict(counts)` | 설계 6.3 기준의 이름마다 어긋난 값 하나로 불합격. 값이 없으면 불합격. 두 상태 중 하나가 0이면 무효 |
| `window_p95(samples, start, end)` | 구간 밖의 값은 빼고, 표본이 없으면 None이며 불합격 |
| `delivery_lag(rows)` | 저장부터 수신까지 p50, p95 |

**검산 SQL**(앱을 거치지 않는다): 결제 DB의 확정 사실(완료된 결제, `COMPLETED` 취소)과 `inbox_event`를 결제·순번으로 대조한 누락과 초과, 주문 상태·누적액·품목의 어긋남, 주문마다 순번 1~4, `outbox_event`의 `PENDING`·`PARKED`, `outbox_event`와 `inbox_event`의 ID 일대일.

- [ ] **Step 1: 위 함수의 실패하는 테스트를 쓰고 구현한다.** Run: `python3 -m unittest discover -s bench/payment -p 'test_*.py'`
- [ ] **Step 2: `outbox-kill`을 만든다.** 주문은 `OrderApp`의 API로 0번부터 하나씩 만든다. `arm_delays`와 검산이 결제 DB의 `orders.id = n + 1`에 기대기 때문이다. 이벤트는 `OrderProxy`(18094, 200ms)를 거쳐 간다. `before_kill`에서 `SIGKILL` 직전 시각을 적는다. `while_down`에서 `PENDING`인 이벤트 ID와 그때까지의 프록시 기록을 읽어 둔다. 프록시가 붙든 응답을 돌려주려 한 뒤여도 `answeredAt`은 남아 있다. `kill_states`에는 이 셋만 넣고, 다시 띄운 뒤의 상태는 쓰지 않는다. 완료 대기는 설계 6.3의 규칙이다.
- [ ] **Step 3: `order-outage`와 `order-cost`를 만든다.**
  - 주문은 `payment_lab.orders`에 `UUID()`로 넣고 `INSERT … SELECT`로 `order_lab.orders`에 옮긴다. `before`는 `registration_id` 열이 없으므로 넣지 않고 주문 서비스도 띄우지 않는다
  - 초당 100건, 결제사 지연 100ms, 예열 30초, 본 구간 120초. 프록시 없이 직접 보낸다
  - `order-outage`의 시간표. `Load(mark=True)`의 `main_started()`를 기준으로 한다(프로세스 시작이 아니다). 본 구간 30초에 주문 서비스를 `SIGKILL`하고, 죽인 시각에서 30초 뒤 다시 띄운다. 중단 구간은 죽인 시각부터 준비가 확인된 시각까지다
  - 준비된 뒤 0.5초마다 **준비 시각 전에 만들어졌고 `SENT`가 아닌** 이벤트의 수를 읽어, 처음 0이 된 시각까지를 밀린 이벤트의 처리 시간으로 적는다. `PARKED`도 세므로 격리된 것이 있으면 0이 되지 않는다. 부하가 끝나고 120초 안에 0이 되지 않으면 시간 대신 "해소되지 않음"과 남은 수를 적는다. 부하가 계속 새 이벤트를 만들므로 전체 `PENDING`으로 재면 끝을 정할 수 없다
  - 부하가 끝나면(k6 종료) 최대 120초 동안 미반영이 0이 되는지 본다. `direct`는 60초 뒤에 한 번 센다. 미반영은 검산 SQL의 누락 수다
  - 중단 구간의 p95는 k6의 `--out csv`에서 `paid_ms` 표본의 시각으로 구한다. 시각 단위를 밀리초로 지정하고 실제 파일로 확인한다
  - 유효 판정은 `measure.load_problem`과 `unfinished_problem`을 그대로 쓴다
  - 커넥션을 빌린 횟수와 획득 p95는 `channel.py`의 방식으로 본 구간 증가분을 쓴다
- [ ] **Step 4: 도구가 어긋남을 잡는지 확인한다.** 작은 회차(주문 30건) 하나를 통과시킨 DB에서 아래를 하나씩 확인한다. 모두 불합격이어야 한다. `sql()`은 부를 때마다 새 연결이므로 `START TRANSACTION; <변경>; <검산 조회 전부>; ROLLBACK;`을 한 번에 보낸다. 검산 조회를 문장 목록으로 돌려주는 `audit_statements()`를 두고 평소 검산도 이것을 쓴다. 끝난 뒤 보통 검산이 다시 통과하는지 본다.

  | 변경 | 제약을 지키는 방법 |
  |---|---|
  | 수신 기록 하나 삭제 | |
  | 주문 하나가 결제 완료에서 멈춤 | `status = 'PAID', canceled_amount = 0` |
  | 누적액 1원 차이 | `status = 'PARTIALLY_CANCELED', canceled_amount = amount - 1` |
  | 품목 하나의 취소 표시 삭제 | |
  | 보내지 않은 이벤트 하나 | `state = 'PENDING', sent_at = NULL` |
  | 수신 기록의 `event_id` 하나 변경 | |

- [ ] **Step 5: 기존 명령이 그대로인지 본다.** `test_bench.py` 전부와 `cancel-kill` 1회. 결과의 키 목록이 6b의 저장된 결과와 같아야 한다.
- [ ] **Step 6: 커밋** `feat: 주문 반영의 강제 종료·중단·비용 실험을 더한다`

---

### Task 10: 실험과 결과 기록

메인 세션이 직접 한다. **시작 전에 이 계획의 코드 전체 검토와 Codex 리뷰를 끝낸다.** 잰 뒤에 코드가 바뀌면 다시 재야 하기 때문이다.

**Files:** Create: `docs/performance/phase6c-order-outbox.md`

- [ ] **Step 1: 조건을 확인한다.** 전원 연결, 저전력 꺼짐, 다른 측정과 빌드 없음, 디스크 여유 10GB 이상. 리뷰가 끝난 커밋에서 아래로 jar를 만들고, 네 jar의 SHA-256과 커밋을 적는다. "전"은 6b 측정에 쓴 `6b.jar`(커밋 `c5d9f02`)다. 없으면 그 커밋을 `git worktree`로 꺼내 만든다.

```bash
./gradlew --offline :bootJar :order-service:bootJar
cp build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/outbox.jar
cp order-service/build/libs/order-service.jar bench/payment/work/order-service.jar
for j in outbox order-service; do git rev-parse HEAD > bench/payment/work/$j.jar.commit; done
```

- [ ] **Step 2: 강제 종료.** `direct`와 `outbox`를 번갈아 3회씩. 무효인 회차는 까닭을 적고 다시 잰다.
- [ ] **Step 3: 주문 서비스 중단.** `direct`와 `outbox`를 번갈아 3회씩.
- [ ] **Step 4: 비용.** `before`와 `outbox`를 번갈아 3회씩. 순서는 묶음마다 바꾼다.
- [ ] **Step 5: 기준을 넘은 항목을 처리한다.** 까닭을 찾아 고치고, 고친 코드가 영향을 주는 실험은 모두 다시 잰다. 앱 코드를 고쳤으면 전체 테스트와 코드 리뷰도 다시 받는다. 기준은 바꾸지 않는다. 고칠 수 없으면 넘은 값과 까닭을 결과에 적는다. 앞의 결과도 지우지 않고 함께 적는다.
- [ ] **Step 6: 결과 문서를 쓴다.** 설계 6.3~6.5의 기준마다 통과 여부와 모든 회차의 값을 적는다. 직접 전송이 커밋 직후 콜백에서 커넥션을 쥔다는 것, 강제 종료에서 직접 전송의 유실이 몇 건이었는지(0건이어도)를 적는다.
- [ ] **Step 7: 커밋** `docs: 주문 반영 실험의 조건과 결과를 적는다`

---

### Task 11: 문서

**Files:** 파일 표의 Task 11

- [ ] **Step 1: ADR.** 0013은 0012의 형식으로 설계 4.1, 4.2와 실측값을 적는다. 0010은 상태 줄에 "Outbox는 [0013](0013-outbox-http-delivery.md)이 대체한다(2027-01). Kafka와 Saga는 그대로다"만 더한다. `docs/adr/README.md`의 두 표를 맞춘다.
- [ ] **Step 2: 운영 문서.** 두 서비스 기동과 비밀값 세 개, V16 적용 절차(이전 버전 앱을 모두 내린다), 격리된 이벤트 처리, 주문 DB를 되돌린 뒤의 절차, 대조 SQL 세 가지. SQL은 실제로 돌려 본 것만 적는다.
- [ ] **Step 3: README, decisions, test-report.** README에는 구성 그림, 주문 API 예시, 실측 결과, 한계(설계 9)를 더한다. 예시는 실제 앱으로 실행해 응답을 맞춘다. 테스트 수는 Task 8의 합계다.
- [ ] **Step 4: 공개 전 확인.** 회사 이름, 지원 관련 내용, 개인 경로, 비밀값이 없는지, 링크가 깨지지 않았는지 본다.
- [ ] **Step 5: Codex 문서 리뷰를 받고 커밋** `docs: 주문 서비스 분리와 Outbox의 결정과 운영을 적는다`

## 완료 뒤

- Codex 리뷰는 코드(Task 9 뒤)와 문서(Task 11)에 각각 최대 3회, 메인 세션이 실행한다.
- 리뷰 횟수, 수정한 것, 기각한 지적과 이유, 남은 문제, 기준을 못 채운 항목을 보고한다.
- push, PR, 병합은 승인을 따로 받는다.

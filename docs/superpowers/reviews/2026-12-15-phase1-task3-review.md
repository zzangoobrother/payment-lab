# Phase 1 Task 3 코드 리뷰 — 리포지토리와 통합 테스트 기반

2026-12-15 · 검토 커밋 `3a3884b` · 변경 파일 11개 · 평가 9/10

**Task 4 진행 가능.** [구현 계획 Task 3](../plans/2026-12-14-phase1-payment-core.md#task-3-스키마-리포지토리-통합-테스트-기반)의 리포지토리, 테스트 지원 클래스, 통합 테스트 6개를 확인했다. P0·P1 문제는 발견하지 못했다. 아래 항목은 회귀 테스트 보완 제안이며 아직 적용하지 않았다.

## 검증 결과

Docker Desktop을 시작한 뒤 프로젝트 루트에서 `./gradlew test --rerun-tasks`를 실행했다. MySQL 9.7과 Mock Gateway를 Testcontainers로 구동했다.

| 범위 | 통과 |
|---|---:|
| 도메인 단위 테스트 | 35/35 |
| MySQL 스모크 테스트 | 1/1 |
| SchemaConstraintTest | 6/6 |
| Mock Gateway | 10/10 |
| 합계 | 52/52 |

## 우선 보완할 테스트 (P2)

대상은 [SchemaConstraintTest.java](../../../src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java)다. 제약 이름은 [V2 마이그레이션](../../../src/main/resources/db/migration/V2__payment_core.sql)과 대조한다.

- [x] **외부 거래 ID의 대소문자 비교를 SQL로 검증한다** (`identifiersAreCaseSensitive`, 101~136행).

  현재 PK로 조회한 문자열은 대소문자를 구분하지 않는 정렬 규칙에서도 원문 그대로 반환된다. 기존 TX-1과 tx-1 두 행을 유지한 채 아래 검증을 추가한다. 비교 규칙이 대소문자를 무시하도록 바뀌면 2건이 조회되어야 테스트가 회귀를 잡는다.

  ```java
  assertThat(jdbcTemplate.queryForObject(
          "SELECT COUNT(*) FROM payment_attempt WHERE provider = ? AND ext_tx_id = ?",
          Integer.class, "A", "TX-1")).isEqualTo(1);
  ```

- [x] **멱등성 범위가 다르면 동일 키를 허용하는지 확인한다** (`duplicateIdempotencyKeyIsRejected`, 92~99행).

  기존 테스트는 operation 차이만 검증해 UNIQUE에서 client_scope가 빠져도 통과한다. ONLINE/PAY/KEY-1 중복 거부와 ONLINE/REFUND/KEY-1 성공에 이어 POS/PAY/KEY-1을 저장하고 총 3행을 확인한다. 두 scope를 각각 조회해 올바른 paymentId가 반환되는지도 확인한다.

- [x] **중복 오류의 원인이 의도한 UNIQUE 제약인지 확인한다** (79\~99행, 139\~146행).

  `DataIntegrityViolationException`만 확인하면 다른 무결성 오류가 발생해도 테스트가 통과할 수 있다. 실제 예외 체인에서 JDBC 오류 코드 1062와 Hibernate가 제공하는 제약 이름의 형식을 확인한다. 테이블 접두사 유무를 고려해 아래 제약을 각각 식별한다. Task 5에서 멱등성 충돌만 재조회할 때 이 결과를 활용한다.

  | 중복 대상 | 기대 제약 이름 |
  |---|---|
  | 원장 참조 | `uk_payment_entry_source_ref` |
  | 멱등 키 | `uk_idempotency_scope_operation_key` |
  | 채널별 주문 참조 | `uk_orders_channel_order_ref` |

- [x] **원장의 nullable Attempt FK를 직접 검증한다** (`fk_payment_entry_attempt`).

  유효한 Leg를 저장하고 네이티브 SQL로 payment_entry를 삽입한다. 존재하지 않는 attempt_id는 해당 FK 위반으로 거부되고, NULL은 허용되는지 각각 확인한다. NULL 허용은 스키마 검증에만 적용한다. 카드 승인 원장 팩토리는 저장된 SUCCEEDED Attempt를 계속 요구한다.

## 후속 검토 (P3)

- [ ] [잠금 대기 관측](../../../src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java#L193)에서 현재 MySQL 인스턴스 전체 대기 건수를 센다. 동시 실행 범위가 커지면 data_lock_waits와 data_locks를 조인해 현재 스키마의 orders 레코드로 좁힌다. 필요하면 A와 B의 연결 ID까지 대조한다.
- [ ] [IntegrationTest](../../../src/test/java/com/paymentlab/support/IntegrationTest.java)는 각 테스트 전에 공유 DB와 Mock 통계를 초기화한다. 병렬 실행을 도입할 때 공유 자원을 사용하는 테스트 간에는 순차 실행을 보장하거나 데이터를 격리한다. T01·T02의 테스트 내부 동시 요청은 유지한다.
- [x] [멱등성 테스트 데이터](../../../src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java#L226)의 고정 paymentId 1을 실제 저장한 결제 ID로 교체한다. DELETE는 AUTO_INCREMENT를 초기화하지 않으므로 1번 결제가 존재한다는 보장이 없다.

## 반영 결과

2026-12-15 커밋 `9562a72`에서 P2 4건과 P3 중 고정 paymentId 교체를 반영했다. 테스트만 수정했고 프로덕션 코드와 V2는 바꾸지 않았다.

- 대소문자 비교: 외부 거래 ID뿐 아니라 원장 참조, 주문 참조, 멱등 키, 요청 ID까지 SQL `WHERE` 비교 건수 1을 단언한다. V2 collation을 일시적으로 `utf8mb4_0900_ai_ci`로 바꾸면 이 테스트가 실패하는 것을 확인했다.
- 제약 확인: 중복 테스트 3개는 오류 코드 1062와 제약 이름을, 신규 `entryAttemptForeignKeyIsEnforced`는 오류 코드 1452와 `fk_payment_entry_attempt`를 단언한다. 공용 헬퍼는 `src/test/java/com/paymentlab/support/ConstraintViolations.java`다.
- 확인한 예외 형식(Hibernate `getConstraintName()`이 `테이블.제약` 형태로 반환)은 Task 5 판별 규칙과 함께 `docs/spec/decisions.md`에 기록했다.
- 범위를 좁힌 재리뷰에서 5건 모두 반영됐고 새 결함은 없었다. `./gradlew :test --tests '*SchemaConstraintTest' --rerun-tasks` 7/7, `./gradlew test --rerun-tasks` 53/53 통과.

남은 항목: 잠금 대기 관측 범위 축소와 병렬 실행 시 공유 자원 격리(P3)는 병렬 테스트를 도입할 때 처리한다.

## 유지할 검증 방식

- 주문 잠금 테스트는 두 독립 트랜잭션, 래치, MySQL 잠금 대기 관측과 커밋 직전 신호를 조합한다. 대기 상한과 finally 정리도 유지한다.
- UNKNOWN의 next_check_at 제약은 네이티브 SQL로 도메인 검사를 우회하고 MySQL 오류 3819와 정상 입력 성공을 함께 검증한다.
- [주문 잠금 조회](../../../src/main/java/com/paymentlab/order/OrderStubRepository.java)는 채널과 주문 참조의 복합 UNIQUE 인덱스에 맞춰 조건을 지정한다. Mock Gateway는 실제 bootJar와 Dockerfile로 구동한다.

## 수정 후 검증

프로젝트 루트에서 아래 명령을 순서대로 실행한다. 체크박스는 해당 검증이 통과하면 갱신한다. 위 52개는 리뷰 시점의 기준 수치다.

```bash
./gradlew :test --tests '*SchemaConstraintTest' --rerun-tasks
./gradlew test --rerun-tasks
```

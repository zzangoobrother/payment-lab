# 결정 기록 (ADR)

중요한 결정 13개를 하나씩 정리했다. 시간순 전체 기록은 [decisions.md](../spec/decisions.md)에 있다.

## 목록

| 번호 | 결정 | 한 줄 까닭 |
|---|---|---|
| [0001](0001-external-call-outside-transaction.md) | 결제사 호출은 트랜잭션 밖에서 한다 | 기다리는 동안 잠금을 쥐지 않고, 죽어도 보낸 기록이 남는다 |
| [0002](0002-inquire-instead-of-reauthorize.md) | 결과를 모르면 다시 승인하지 않고 조회로 확정한다 | 다시 승인하면 이중 결제가 될 수 있다 |
| [0003](0003-idempotency-with-mysql-constraints.md) | 멱등성과 주문 중복 차단은 MySQL의 제약과 잠금으로 한다 | 판정하는 곳이 DB 하나다 |
| [0004](0004-recovery-task-table-with-lease.md) | 복구 작업은 DB 테이블과 lease로 돌린다 | 앱이 죽어도 할 일이 남는다 |
| [0005](0005-provider-isolation-and-safe-failover.md) | 결제사마다 장애를 격리하고, 보내지 않은 것이 확실할 때만 우회한다 | 두 결제사가 모두 승인하는 일을 막는다 |
| [0006](0006-point-reserve-then-confirm.md) | 포인트는 예약 뒤 확정하고, 영구 실패면 카드를 보상 취소한다(예약 해제는 명세와 다름) | 결과를 모르는 동안 두 번 쓰이지 않게 한다 |
| [0007](0007-no-spring-batch.md) | 정산에 Spring Batch를 쓰지 않는다(명세와 다름) | 처음 까닭은 기록이 없다. 뒤에는 실행 기록이 두 벌이 되는 것을 피했다 |
| [0008](0008-immutable-settlement-close.md) | 마감한 정산은 고치지 않고 조정을 남긴다 | 그때 확정한 값을 보존한다 |
| [0009](0009-pull-forward-on-provider-recovery.md) | 결제사가 살아나면 밀린 조회를 앞당긴다 | 조회 간격을 지키면서 긴 장애 뒤를 빨리 끝낸다 |
| [0010](0010-no-kafka-outbox-saga.md) | Kafka, Outbox, Saga를 도입하지 않는다 | 정할 때는 앱 하나, DB 하나였다. Outbox는 [0013](0013-outbox-http-delivery.md)이 대체했다 |
| [0011](0011-reserve-slots-for-pos.md) | 승인 한도에 매장 몫을 남기는 설정을 두고, 기본은 끈다 | 과부하에서 매장을 지키지만, 원래 견디던 부하를 아주 조금 깼다 |
| [0012](0012-one-cancel-at-a-time.md) | 한 결제의 취소는 한 번에 하나만 진행한다 | 지금의 잠금·상태·복구 구조를 그대로 쓴다. 대신 앞 취소를 기다린다 |
| [0013](0013-outbox-http-delivery.md) | 결제 확정은 Outbox에 저장하고 HTTP로 주문 서비스에 보낸다 | 주문 서비스가 멈춰도 사라지지 않는다. 대신 커넥션 사용이 는다 |

## 명세의 기술 선택과 실제

"명세"는 설계 제안서 p.16의 8개 항목이다.

| 명세 | 실제 | 다르면 까닭 |
|---|---|---|
| Java 21 + Spring Boot 3.x | Java 21 + Spring Boot 4.2.0 | 버전을 올린 까닭은 기록이 없다. 명세는 "정확한 지원 버전은 구현 시 확인"이라고 적었다 |
| MySQL 8.x + Flyway | MySQL 9.7(LTS) + Flyway | 까닭은 기록이 없다 |
| JPA + 필요한 SQL | JPA + 필요한 SQL(네이티브 쿼리) | 같다 |
| Resilience4j (결제기관별 CB/timeout/bulkhead) | Resilience4j 2.4.0의 `circuitbreaker`, `bulkhead` 코어 모듈만 사용. timeout은 HTTP 클라이언트 설정 | Spring Boot 스타터를 쓰지 않은 까닭은 기록이 없다 |
| Spring Batch | 쓰지 않음 | [0007](0007-no-spring-batch.md) |
| Testcontainers + Mock HTTP 서버 | 같다. Mock은 별도 모듈 `mock-gateway`의 컨테이너 | 같다 |
| Micrometer + 로컬 관측 도구 | Micrometer + Prometheus, Grafana(Docker Compose). Datadog은 쓰지 않음 | 같다. 명세가 Datadog을 선택 사항으로 뒀다 |
| Kafka / Outbox / Saga (MVP 미도입) | Outbox만 도입(Phase 6c). Kafka와 Saga는 도입하지 않음 | 서비스를 나눠 결제 결과를 전해야 했다. [0010](0010-no-kafka-outbox-saga.md), [0013](0013-outbox-http-delivery.md) |

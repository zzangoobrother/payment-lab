# Phase 3 Task 2 코드 리뷰 — 포인트 스키마와 도메인

2026-12-23 · `0da72ee`, `4959394` · P1 0건, P2 1건, P3 1건 · **수정 후 승인 권장**

## Claude Code 작업 요청

[Task 2](../plans/2026-12-23-phase3-point.md#L72)의 예약 금액과 상태에 대해 DB가 허용하는 값을 Java 도메인과 일치시킨다. 아래 두 지적을 실제 MySQL 테스트로 재현하고 스키마와 테스트를 보완한다. V7이 이미 공유 환경에 적용됐다면 체크섬이 바뀌지 않도록 다음 버전의 Flyway 마이그레이션으로 변경한다. 기존 데이터가 제약을 위반하면 임의로 수정하지 않고 원인을 보고한다.

완료 후 변경 파일, 마이그레이션 방식과 선택 근거, 수정 전후 테스트 결과, 미반영 사항을 보고한다.

## P2-1. 예약 금액에 양수 제약을 추가한다

[V7 L51](../../../src/main/resources/db/migration/V7__point.sql#L51) · [PointReservation.hold](../../../src/main/java/com/paymentlab/point/domain/PointReservation.java#L71) · [MoneyConverter](../../../src/main/java/com/paymentlab/shared/money/MoneyConverter.java)

도메인은 양수만 허용하지만 point_reservation.amount는 BIGINT NOT NULL이라 직접 SQL로 0과 음수를 저장할 수 있다. 음수가 저장되면 예약 조회 중 Money 변환이 실패해 카드 승인 후 포인트 확정 가능 여부를 판단하는 단계까지 도달하지 못할 수 있다.

- `CONSTRAINT chk_point_reservation_amount CHECK (amount > 0)`을 추가한다. 기존 point_reservation_lot의 배분 금액 제약은 유지한다.
- [SqlFailureSummary](../../../src/main/java/com/paymentlab/shared/logging/SqlFailureSummary.java)의 허용 목록에 새 제약 이름과 테이블명을 등록한다.
- [PointSchemaTest](../../../src/test/java/com/paymentlab/point/infrastructure/PointSchemaTest.java)에서 정상 예약을 만든 뒤 JDBC로 amount를 0과 −1로 각각 변경한다. 두 경우 모두 해당 CHECK 위반으로 거부되고 원래 금액이 유지되는지 확인한다.

## P3-1. 예약 상태 CHECK가 Java enum과 같은 문자열만 허용하도록 한다

[V7 L52~60](../../../src/main/resources/db/migration/V7__point.sql#L52) · [Compose 기본 collation](../../../docker-compose.yml#L15) · [PointReservation.status](../../../src/main/java/com/paymentlab/point/domain/PointReservation.java#L40)

status 컬럼이 기본값 utf8mb4_0900_ai_ci를 상속하면 CHECK가 held나 Held를 HELD와 같게 비교할 수 있다. Java enum은 대소문자를 구분하므로 DB가 허용한 값을 엔티티로 읽지 못할 수 있다.

- status에 `VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL`을 명시하고 기존 네 상태의 CHECK를 유지한다.
- PointSchemaTest에서 JDBC로 held, Held, INVALID를 각각 저장했을 때 `chk_point_reservation_status` 위반으로 거부되는지 확인한다. INVALID만으로는 대소문자 비교 문제를 검출할 수 없다. HELD, CONFIRMED, RELEASED, RESTORED는 정상 저장되고 Java enum으로 읽혀야 한다.

## 기존 검증과 수정 후 통과 기준

리뷰 당시 HEAD `23885df`에서 아래 명령으로 도메인 19건과 MySQL 스키마 6건이 통과했다. 기존 25건에는 이번에 제안한 직접 SQL 위반 사례가 포함되지 않았다. 전체 회귀 테스트는 리뷰 당시 실행하지 않았다.

```bash
./gradlew --offline :test --tests 'com.paymentlab.point.domain.*' --tests '*PointSchemaTest' --rerun-tasks
```

수정 후 위 명령과 `./gradlew --offline :test --rerun-tasks`로 신규 제약, 허용 목록 대조 및 기존 동작을 검증한다. Lot 잠금 순서와 만료일 우선 배분, 예약의 멱등 전이, 원장 부호, I-04 검사, 계정 updated_at 갱신은 기존 동작을 유지한다.

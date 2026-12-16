# payment-lab

Phase 1 결제 코어 학습 프로젝트. 카드 단일 결제의 생성·조회 API를 만들고, 승인/거절/미확정 처리와 멱등 요청·주문 중복 차단을 실제 MySQL 9.7과 별도 프로세스 Mock Gateway로 검증한다.

- 명세·확정 결정: [docs/spec/decisions.md](docs/spec/decisions.md)
- 구현 계획: [docs/superpowers/plans/2026-12-14-phase1-payment-core.md](docs/superpowers/plans/2026-12-14-phase1-payment-core.md)

## 사전 요구사항

- JDK 21 (Gradle toolchain이 요구)
- Docker (테스트의 Testcontainers와 로컬 실행의 MySQL·Mock Gateway)

## 테스트

```bash
./gradlew test
```

Mock Gateway jar를 먼저 만들고 Docker로 MySQL과 Mock Gateway 컨테이너를 띄워 실행한다.

## 로컬 실행

프로젝트 루트에서 순서대로 실행한다.

```bash
# 1. Mock Gateway jar 빌드 (Dockerfile이 build/libs/mock-gateway.jar를 복사한다)
./gradlew :mock-gateway:bootJar

# 2. MySQL(3306)과 Mock Gateway A(8091) 기동
docker compose up -d --build

# 3. 앱 기동 (local 프로파일이 MySQL과 Mock Gateway 주소를 설정한다)
./gradlew bootRun --args='--spring.profiles.active=local'
```

결제할 주문은 Phase 1에서 Stub이므로 직접 넣는다.

```bash
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab payment_lab <<'SQL'
INSERT INTO orders (order_ref, channel, member_id, amount, created_at)
VALUES ('O-1001', 'ONLINE', 1, 80000, NOW(6));
SQL
```

결제 요청 (본문은 엄격 JSON: 중복 키·알 수 없는 enum·소수 금액은 400). `authToken`이 `mock-approve`/`mock-decline`/`mock-delay-<ms>`이면 Mock Gateway가 승인/거절/지연한다.

```bash
curl -i -X POST http://localhost:8080/v1/payments \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: key-0001' \
  -d '{"orderRef":"O-1001","channel":"ONLINE","legs":[{"method":"CARD","amount":80000}],"authToken":"mock-approve"}'
```

응답: 새 결제 최종 201, 비최종 202, 같은 키 재요청 최종 200·비최종 202, 같은 키에 다른 내용 409.

종료:

```bash
docker compose down        # 데이터까지 지우려면 -v
```

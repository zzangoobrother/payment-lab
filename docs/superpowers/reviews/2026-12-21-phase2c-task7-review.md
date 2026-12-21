# Phase 2c Task 7 코드 리뷰

대상 커밋 `eb24e0b` · [구현 계획](../plans/2026-12-20-phase2c-routing.md#task-7-같은-결제-안의-결제사-우회tx2)

## Claude Code 작업 요청

아래 회귀 테스트를 보강하고 관련 테스트를 실행해 결과를 보고해 주세요. 현재 구현은 NotSent에서만 우회하고 TX2' 반환 후 다음 승인 호출을 수행합니다. 이번 리뷰에서 결제 상태 전이 자체의 결함은 발견하지 못했습니다.

### 1. Medium — B 호출 전 커밋 여부를 독립된 연결에서 검증

[PaymentFailoverTest.java L119–148](../../../src/test/java/com/paymentlab/payment/PaymentFailoverTest.java#L119)

현재 B 호출 훅은 호출 스레드에서 JdbcTemplate으로 조회합니다. 앞으로 B 호출이 TX2' 안으로 이동하면 같은 트랜잭션에 참여해 미커밋 변경을 읽을 수 있습니다. 특히 flush 후 커밋 전에 B를 호출하는 회귀도 통과할 수 있습니다.

- B 호출 훅에서 실제 트랜잭션 활성 여부를 기록하고 pay 반환 후 false인지 검사합니다.
- 기존 조회를 별도 스레드 또는 REQUIRES_NEW 읽기 트랜잭션에서 실행합니다. B 전송 전에 조회를 끝내고 기존 다섯 가지 상태 검증을 유지합니다.

### 2. Low — TX1 이후 새로 열린 회로를 건너뛰는 경로 추가

[PaymentService.java](../../../src/main/java/com/paymentlab/payment/application/PaymentService.java#L67) · [PaymentFailoverDisabledTest.java L72](../../../src/test/java/com/paymentlab/payment/PaymentFailoverDisabledTest.java#L72)

현재 FORCED_OPEN 사례는 TX1 전에 회로를 엽니다. 우회 루프에서 isOpen 검사를 제거해도 이 테스트는 통과합니다.

- 정책을 [DEAD, A, B]로 설정하고 beforeFailover 훅에서 A를 FORCED_OPEN으로 바꿉니다. 시도가 DEAD와 B 두 건뿐이고 A 승인 호출 0회, B 승인 호출 1회, 최종 PAID인지 확인합니다. 회로 상태를 테스트 후 복원합니다.

### 3. Low — 우회 중단 후 복구 대상과 외부 호출 횟수 검증

[PaymentFailoverTest.java L270–281, L319–345](../../../src/test/java/com/paymentlab/payment/PaymentFailoverTest.java#L270)

- TX2' 롤백 테스트는 첫 시도 SENDING과 작업 PENDING에서 끝납니다. 계획 Review Focus 2에 따라 시계를 진행하고 worker를 실행해 첫 결제사의 원래 merchantRequestId로만 조회했는지 gateway spy로 확인합니다. DEAD는 닫힌 포트이므로 확정 미처리 결과가 필요하면 조회 응답만 스텁합니다.
- TX2' 커밋 후 B 전송 전 중단 테스트에서는 B의 inquireCalls가 1이고 authorizeCalls가 0인지 확인합니다. approvedCount가 0이어도 승인 요청을 보냈다가 거절됐을 수 있습니다.

## 리뷰 시 검증

아래 명령으로 19건 통과. git diff HEAD^ HEAD --check 통과. 전체 스위트와 AcceptanceTest 3회 반복은 이번 리뷰에서 실행하지 않았습니다.

```sh
./gradlew --offline :test --tests '*PaymentFailover*' --tests '*RecoveryTaskServiceLeaseTest' --tests '*PaymentNotSentTest'
```

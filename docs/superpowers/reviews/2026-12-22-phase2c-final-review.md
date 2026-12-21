# Phase 2c 최종 코드 리뷰

검토 범위는 `52da2c4..74ce8f4`입니다. Task 1~9와 최종 리뷰 후속 수정 두 건을 포함합니다. 아래는 코드 경로 분석으로 확인한 운영 설정과 테스트 환경의 위험입니다. 해당 오설정은 이번 실행에서 직접 주입하지 않았습니다.

## Claude Code 작업 요청

### 1. Medium — 정책에서 빠진 결제사도 기존 거래의 취소와 복구에 필요함

[RoutePolicyLoader L63–73](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyLoader.java#L63) · [CancelPreparation L115–119](../../../src/main/java/com/paymentlab/payment/application/CancelPreparation.java#L115) · [HttpPaymentGateway L237–242](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L237)

A의 PAID 결제와 UNKNOWN 시도가 남은 상태에서 새 정책을 B 전용으로 전환하고, 다음 배포에서 A 설정을 삭제하면 활성 정책 검증은 통과합니다. 기존 결제 취소는 A의 회로를 찾지 못해 IllegalStateException으로 실패합니다. 복구 워커는 A 클라이언트 조회 실패를 INQUIRY_EXCEPTION으로 기록하며 반복 실패 시 작업이 격리됩니다.

특히 A 이름을 B의 별도 원장에 재사용하면 두 DB가 모두 온전해도 A의 승인 기록을 찾지 못합니다. [Mock 조회](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L98)가 기한 후 미처리를 확정하면 [복구 반영](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L85)이 실제 승인 건을 실패로 닫을 수 있습니다.

- README 정책 변경 절차에 신규 라우팅 제외와 클라이언트 설정 제거의 차이를 명시합니다. 취소 가능한 원승인과 미확정 거래가 남아 있는 동안 동일한 결제사 ID와 동일한 원장에 접근하는 설정을 유지합니다. 원장 매핑 오류가 의심되면 기존 승인 기록 유실 대응 절차를 적용합니다.
- 배포 전 점검 쿼리 또는 기동 검증으로 미확정 시도와 취소 가능한 결제의 승인 원장이 참조하는 결제사 설정 누락을 탐지합니다. 완료된 모든 과거 거래에 영구적으로 설정을 강제하지 않습니다.
- B 전용 정책 전환 뒤에도 A의 기존 승인 취소와 UNKNOWN 조회는 A에서만 처리되는지 검증합니다. 설정이 누락된 경우 B로 대체하지 않습니다.

### 2. Medium — 잘못된 카드 그룹과 채널이 정상 정책으로 적재됨

[RoutePolicyLoader L53–73](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyLoader.java#L53) · [RoutePolicySnapshot L27–43](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicySnapshot.java#L27)

기본 규칙이 A이고 특수 규칙이 ('PREMIUM', 'online') → B인 버전은 검증을 통과합니다. 실제 요청은 Channel.name()의 ONLINE으로 조회하므로 Java Map에서 특수 규칙이 일치하지 않아 A로 전송됩니다. ('premium', '*')도 같은 문제입니다. 잘못된 새 정책이 기존 정상 스냅샷을 교체합니다.

- 규칙 적재 시 channel은 * 또는 Channel의 정확한 이름, card_group은 * 또는 API와 같은 대문자·숫자·밑줄 1~16자로 제한합니다. 유효한 사용자 정의 그룹은 허용합니다.
- 잘못된 키는 PolicyValidationException으로 거부하고 입력 원문은 로그에 넣지 않습니다. 초기 적재 실패와 주기 갱신 시 이전 버전 및 경로 유지를 검증합니다.

### 3. Low — 테스트가 localhost TCP 9번 포트의 연결 거부를 가정함

[DeadGateway L5–19](../../../src/test/java/com/paymentlab/support/DeadGateway.java#L5)

낮은 포트 번호만으로 리스너 부재를 보장할 수 없습니다. 9번 포트에 서비스가 떠 있으면 연결 거부를 기대하는 테스트가 응답 timeout 등 다른 경로로 진입할 수 있습니다. 테스트가 소유하는 비수신 소켓을 사용하거나, 최소한 테스트 시작 전 각 주소에서 연결 거부를 확인하고 점유 시 원인이 드러나게 실패시키세요. 실제 HTTP 연결 거부 분류를 검증하는 테스트는 유지합니다.

## 검증 결과

- `./gradlew --offline build --rerun-tasks` 성공. 앱 557건과 Mock Gateway 92건, 총 649건 통과. 실패·오류·건너뜀 0건.
- `git diff 52da2c4 HEAD --check` 통과. payment에서 recovery·ops 직접 import 0건.
- 이번 리뷰에서는 전체 빌드를 1회 수행했고 별도 인수 테스트 5회 반복은 수행하지 않았습니다.

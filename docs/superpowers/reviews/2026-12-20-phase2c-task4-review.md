# Phase 2c Task 4 코드 리뷰 — 승인 연결 실패 분류

2026-12-20 · 1afeeff · High 0건, Medium 1건, Low 1건

## Claude Code 작업 요청

[Task 4](../plans/2026-12-20-phase2c-routing.md#L206)와 [설계 §5.6](../specs/2026-12-20-phase2c-routing-design.md#L160)을 대조해 아래 지적을 검토하고 타당한 항목을 코드와 테스트에 반영한다. 연결 거부·연결 timeout 판정과 비활성화 설정, 조회·취소의 기존 분류, 최종 NotSent와 복구 작업 DONE의 동일 TX2 처리는 유지한다.

## M-1. 응답을 받은 이후의 예외에도 연결 전 실패 판정이 적용된다

[HttpPaymentGateway L125–144](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L125) · [readRaw L240–254](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L240)

authorize의 catch는 exchange 전체를 감싼다. 응답 콜백에 진입한 뒤 readRaw에서 발생한 IOException도 RestClientException으로 감싸지면 isBeforeConnection의 검사 대상이다. 예를 들어 HTTP 200 응답의 본문 스트림이 ConnectException을 원인으로 가진 IOException을 던지면 이미 응답을 받은 사실보다 예외 타입이 우선되어 NotSent가 될 수 있다. 그러면 현재는 FAILED와 조회 작업 DONE으로 확정되고 Task 7에서는 다른 결제사로 우회할 수 있다. 운영 JDK 클라이언트에서 이 예외 조합의 자연 발생은 확인하지 못했다.

- 응답 콜백 진입 이후의 본문 읽기 실패는 항상 Unknown으로 처리한다. 콜백에서 읽기 예외를 별도로 처리하거나 호출별 응답 수신 여부로 연결 전 판정을 제한한다.
- 테스트용 응답으로 HTTP 200 헤더를 제공한 후 본문 읽기에서 연결 예외를 중첩한 IOException을 던져 Unknown을 검증한다. 기존 전송 전 중첩 예외 테스트도 함께 유지한다.

## L-1. POST 재전송 테스트는 요청 첫 바이트만 읽고 연결을 닫는다

[HttpPaymentGatewayTest L301–328](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L301)

in.read() 한 번으로 카운터를 올리고 연결을 닫으므로 승인 본문 전체를 수신한 뒤 응답만 유실되는 경우가 검증되지 않는다. 서버 스레드의 예외도 무시하고 고정 300ms를 기다린다.

- 기존 조기 종료 케이스와 별도로 로컬 HTTP 서버에서 POST 본문 전체를 읽고 requestId를 확인한 후 응답 없이 종료한다. 동일 요청 수 1회와 Unknown을 확인한다.
- 서버 오류를 테스트 스레드로 전달하고 고정 sleep을 제거한다. 동기 호출 완료와 서버 측 처리 완료를 기준으로 검증한다.

## 검증

GatewayConfigTest 12건, HttpPaymentGatewayTest 56건, PaymentNotSentTest 1건, RecoveryLeaseCheckTest 4건과 커밋 공백 검사 통과. 전체 회귀 테스트와 M-1의 합성 예외 재현은 실행하지 않았다.

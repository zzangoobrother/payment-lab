# Phase 2b Task 5 코드 리뷰 — 결제사 취소 포트와 HTTP 어댑터

2026-12-19 · High 0건, Medium 0건, Low 3건 · **Task 5 승인 가능, Task 6 진행 가능**

## Claude Code 작업 요청

커밋 `944d0bc`, `31e7757`을 [구현 계획 Task 5](../plans/2026-12-19-phase2b-cancel.md#L267)와 [취소 설계 §5.1](../specs/2026-12-19-phase2b-cancel-design.md#L152)에 대조하고 아래 세 항목을 반영한다. L-2의 금액 불일치 테스트를 우선 작성한다. Task 6의 TX2 금액 대조 로직은 이번 변경에 포함하지 않는다. 완료 후 항목별 변경 내용, 미반영 사유와 실제 검증 결과를 보고한다.

## Low

### L-1. 취소 조회에서 CONFLICT를 명시적으로 매핑한다

[HttpPaymentGateway.java L436](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L436)

현재는 parseCancelBody가 허용 상태를 먼저 검사하므로 알 수 없는 상태는 Failed가 된다. 다만 향후 허용 목록만 확장하고 switch에 새 상태를 추가하지 않으면 default가 해당 상태를 Conflict로 분류한다.

**수정 권고** — classifyCancelInquiry의 마지막 분기를 다음과 같이 변경한다.

```java
case "CONFLICT" -> new CancellationInquiryResult.Conflict();
default -> new CancellationInquiryResult.Failed(REASON_UNKNOWN_STATUS);
```

**검증** — 기존 inquireCancellationMapsAllStatuses와 unknownStatusIsFailed에서 CONFLICT는 Conflict로, 미지원 상태와 status 누락은 Failed("UNKNOWN_STATUS_VALUE")로 반환되는지 확인한다.

### L-2. 취소 응답의 경계값과 금액 전달 계약을 테스트한다

[HttpPaymentGatewayTest.java L596](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L596) · [L639](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L639) · [L709](../../../src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java#L709)

기존 cancelJson과 inquireCancelJson을 활용해 아래 조건을 검증한다. 오류는 POST에서 CancelResult.Unknown, GET에서 CancellationInquiryResult.Failed로 반환되는지 사유 코드까지 단언한다. 각 사례에서 검사 대상 이외의 필드는 유효하게 유지한다.

| 입력 조건 | 기대 결과 |
|---|---|
| REJECTED의 rejectCode 누락, JSON null, 공백 | `INVALID_DECLINE_CODE` |
| CANCELED의 cancelExtTxId 64자 | Canceled에 ID 그대로 전달 |
| CANCELED의 cancelExtTxId 65자 | `INVALID_EXT_TX_ID` |
| amount가 JSON 정수 9223372036854775808 | `INVALID_AMOUNT` |
| REJECTED에 유효한 rejectCode와 cancelExtTxId가 함께 존재 | `CONFLICTING_RESULT_FIELDS` |
| POST 요청 금액 1,000원, 응답 금액 900원 | Canceled와 Rejected 모두 `Money.won(900)` 반환 |

**금액 대조 책임** — 어댑터는 양의 long 범위 JSON 정수인지 검증하고 응답 금액을 그대로 전달한다. 취소 Attempt 금액과의 일치 여부는 [설계 §5.3](../specs/2026-12-19-phase2b-cancel-design.md#L234)에 따라 반영 계층에서 판단한다. GET 요청에는 금액이 없으므로 응답 금액의 전달만 확인한다.

### L-3. 클래스 설명에 취소와 취소 조회를 포함한다

[HttpPaymentGateway.java L43–49](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L43)

클래스 Javadoc은 승인·승인 조회 경로와 APPROVED·DECLINED만 설명한다. 취소 POST와 조회 GET 경로를 추가하고 HTTP 200에서 검증된 CANCELED·REJECTED를 취소 확정 결과로 반환한다고 명시한다. 유효한 조회 상태와 검증 실패를 구분해 설명한다.

## 유지할 동작

- 중복 키, 후행 토큰, UTF-8, Content-Type, 요청 ID, 응답 크기 상한과 amount 검증을 기존 공통 로직으로 처리한다.
- 취소 POST의 202·409·410·503·400은 Unknown으로 유지한다. 조회의 NOT_FOUND·NOT_FOUND_FINAL·PENDING·CONFLICT는 확정 근거 필드가 없거나 null일 때만 해당 결과로 반환한다.
- 미등록 결제사 설정 오류는 전파한다. 사유 코드는 [결정 기록](../../spec/decisions.md#L98)을 따른다.

## 검증 기록과 수정 후 확인

리뷰 시점에 HttpPaymentGatewayTest 44건과 GatewayConfigTest 11건이 모두 통과했다. `git diff --check 3b05067`도 통과했다. 앱 전체 테스트는 이번 리뷰에서 실행하지 않았다.

수정 후 아래 명령을 실행하고 추가된 테스트를 포함한 통과·실패 건수를 보고한다.

```sh
./gradlew --offline :test --tests '*HttpPaymentGatewayTest' --tests '*GatewayConfigTest' --rerun-tasks
git diff --check
```

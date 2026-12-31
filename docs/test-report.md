# 테스트 리포트

무엇을 확인했고 무엇은 확인하지 않았는지를 적은 문서다. 개인 프로젝트이며 결제사는 Mock이다. 불변식 I-01\~I-06은 설계 제안서 p.4, 시나리오 T01\~T11은 설계 제안서 p.18의 항목이다.

## 1. 결론

| 항목 | 값 |
|---|---|
| 자동 테스트 | 2,035건(앱 1,883건, mock-gateway 152건). 실패 0, 오류 0, 건너뜀 0 |
| 실행 | 2026-12-31 00:16~00:23, 커밋 `e04aed5`. 그 뒤의 `0134e1a`, `f25f985`는 기존 테스트의 단언과 그에 쓰는 관측 코드를 보강하고 도우미를 옮긴 것이며, 바뀐 클래스를 다시 돌려 통과했다. `src/main`은 `e04aed5` 뒤로 바뀌지 않았다 |
| 마지막 전체 실행 | 2026-12-31 23:58~2027-01-01 00:05, 커밋 `dbe5a57`(그 뒤는 문서만 바뀐다). 2,035건 중 1건 실패. `OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`가 `point_lot` 삽입의 DB 교착으로 실패했다. 6a 이전부터 있던 간헐 실패이고(`decisions.md`의 4c, 5a 기록) 원인은 아직 고치지 않았다. 그 클래스를 세 번 다시 돌리니 모두 통과했다 |
| 명령 | `caffeinate -is ./gradlew --offline --parallel -I <힙 2GB init 스크립트> :mock-gateway:test --rerun :test --rerun` |
| 측정 도구의 파이썬 테스트 | `bench/payment` 88건 통과(2026-12-31), `bench/settlement` 58건 통과(2026-12-28) |

- I-01\~I-06과 T01\~T11에 이어지는 테스트가 있다. 다만 명세의 조건을 일부만, 또는 다른 방법으로 확인한 곳이 있다(2, 3절).
- 프로세스를 강제로 끝내는 시험은 자동 테스트에 없다. 5c·5d의 측정에서 확인했다.

## 2. 불변식

용어: Leg는 결제를 수단(카드, 포인트)별로 나눈 한 몫이다. lease는 작업 하나를 한 실행이 잠시 맡아 두는 기한이다. SENDING은 결제사에 보내기로 저장했고 결과를 아직 반영하지 않은 상태, UNKNOWN은 결과를 모르는 상태다. 회로 OPEN은 실패가 잦은 결제사로 새 승인을 보내지 않는 상태다.

표의 테스트는 `클래스.메서드`다. "지키는 곳"의 소문자 이름은 DB 제약이다.

| 불변식 | 지키는 곳 | 검증하는 테스트 |
|---|---|---|
| I-01 요청 금액 = Leg 금액 합. 모든 금액은 양수 KRW 정수 | `Payment.start`, 설정 `accept-float-as-int: false`, `chk_payment_amount`, `chk_payment_leg_amount` | `PaymentTest.rejectsLegSumMismatch`, `rejectsNonPositiveLegAmount`, `legSumOverflowIsAmountMismatch`, `PaymentServiceIntegrationTest.amountMismatchCreatesNothing`, `MoneyTest.rejectsNegativeValue`, `PaymentApiTest.fractionalAmountIsRejected` |
| I-02 PAID면 모든 Leg가 승인·사용 확정이고 합계가 결제액과 같다 | `Payment.markPaid`, `CardLedgerEvidence` | `PaymentTest.markPaidRequiresAllLegsApprovedAndSumEqualsAmount`, `markPaidRejectsDuplicateOrMissingLeg`, `rejectsInvalidApprovalEvidence`, `CardLedgerEvidenceTest.cardLedgerEvidenceKeepsAttemptChecks`, `PointPaymentTest.pointOnlyPaymentIsPaidInOneTransaction` |
| I-03 Leg 누적 취소액 ≤ 승인액. CANCELED면 순결제액 0 | `Payment.markCanceled`, `uk_payment_entry_leg_action` | `PaymentTest.markCanceledRequiresCancelEqualToAuthorizationPerLeg`, `markCanceledRejectsMissingCancellation`, `PointAcceptanceTest.t08bLostCancelResponseRestoresExactlyOnce` |
| I-04 총 잔액 = 원장 합. 사용 가능 = 총 잔액 − 예약 ≥ 0 | 계정 행 잠금, `chk_point_account_amounts` | `PointAcceptanceTest.t06ConcurrentPointUseKeepsAvailableNonNegative`, `t07CardDeclineAfterReservationLeavesNoUse`, `t08bLostCancelResponseRestoresExactlyOnce`(셋 다 `PointInvariants.check` 호출), `PointSchemaTest.accountReservedAboveBalanceIsRejected` |
| I-05 같은 명령·외부 참조는 원장에 최대 1회. UNKNOWN은 새 승인의 근거가 아니다 | `uk_idempotency_scope_operation_key`, `uk_payment_entry_source_ref`, `uk_point_ledger_ref_action`, `uk_payment_attempt_provider_request`, 주문 행 잠금 | `PaymentConcurrencyAcceptanceTest.t01_sameKeyConcurrent20Requests`, `SchemaConstraintTest.duplicateSourceRefIsRejected`, `duplicateIdempotencyKeyIsRejected`, `PointSchemaTest.duplicateUseLedgerForSameLegIsRejected`, `PaymentServiceIntegrationTest.newPaymentRejectedWhileUnknown`, `RecoveryAcceptanceTest.t03_responseLostIsRecoveredToPaid` |
| I-06 확정한 정산 스냅샷은 고치지 않고 변화는 조정으로 남긴다 | 항목·라인·조정 엔티티의 `updatable = false`, `uk_settlement_item_source_ref` | `SettlementAcceptanceTest.t11a_closedRunSurvivesRetroactivePolicy`, `t11c_depositShortIsAdjustedClosedAndConfirmedLater`, `CloseSettlementJobTest.adjustmentDoesNotChangeTargetItemOrItsRunHash`, `staleRunCannotWriteAfterNewRunClosed`, `InsertOnlyEntitiesTest.insertOnlyEntitiesHaveNoUpdatableColumnOrMutator`, `SettlementSchemaTest.sameSourceRefCannotBeItemTwice` |

확인의 빈 곳은 다음과 같다.

- **I-01:** Leg 합이 요청 금액과 같다는 조건은 코드만 지킨다. 금액 `CHECK` 두 개를 DB에 직접 어겨 보는 테스트는 없다.
- **I-02:** DB 제약은 없고 코드가 지킨다.
- **I-03:** 전액 취소만 지원한다. 그래서 "≤"가 아니라 "승인액과 같다"를 검사한다. 승인액보다 큰 취소를 따로 넣어 보는 테스트는 없다.
- **I-04:** 원장 합과 잔액이 같다는 등식은 DB 제약이 아니다. 테스트가 정해 둔 회원 한 명에 대해 확인한다.
- **I-05:** `uk_payment_attempt_provider_request`를 DB에 직접 어겨 보는 테스트는 없다.
- **I-06:** DB는 `UPDATE`를 막지 않는다. 앱의 코드 구조와, 저장된 행에서 해시를 다시 계산해 견주는 테스트로 지킨다.

## 3. 시나리오

| 번호 | 조건 (설계 제안서 p.18) | 테스트 | 명세와 다르게 확인한 점 |
|---|---|---|---|
| T01 | 같은 키로 동시 20회: 결제 1개, 승인 1회, 원장 1회. 다른 내용은 409 | `PaymentConcurrencyAcceptanceTest.t01_sameKeyConcurrent20Requests`, `t01_sameKeyDifferentPayloadIs409` | 409는 동시가 아니라 순서대로 두 번 보내 확인한다 |
| T02 | 같은 주문, 다른 키 동시 요청: 활성 결제 1개, 중복 승인 없음 | `PaymentConcurrencyAcceptanceTest.t02_sameOrderDifferentKeysConcurrent20Requests` | 없음 |
| T03 | 승인 저장 뒤 응답 timeout: UNKNOWN 유지, B 승인 0회, 조회 뒤 PAID 1회 | `RecoveryAcceptanceTest.t03_responseLostIsRecoveredToPaid`, `RoutingAcceptanceTest.t05_connectRefusedVsResponseTimeout` | "B 승인 0회"는 둘째 테스트가 timeout 직후까지만 확인한다. 조회로 확정한 뒤 B가 0회인 것은 `t05_alreadySentToAIsResolvedByInquiringA`가 본다. 복구는 테스트 시계를 옮기고 작업자를 직접 불러 돌린다 |
| T04 | 결제사 성공 직후 DB 오류나 프로세스 종료: SENDING 복구, 재승인 0회, 원장 1개 | `RecoveryAcceptanceTest.t04_transactionFailureIsRecoveredWithoutReauthorization` | 자동 테스트는 DB 오류를 결과 반영 단계의 예외로 흉내 낸다. 프로세스 종료는 [5d 측정](performance/phase5d-payment-load-recovery.md)에서 앱을 `SIGKILL`해 3회 확인했다(남은 SENDING 11건씩 모두 확정, 검산 통과). 부하를 건 지 10초째에 끊은 것이라 "결제사 성공 직후"를 겨냥한 것은 아니다 |
| T05 | A 회로 OPEN: 새 결제는 B 승인, 이미 A에 보낸 거래는 A 조회 | `RoutingAcceptanceTest.t05_newPaymentGoesToBWhileAOpen`, `t05_alreadySentToAIsResolvedByInquiringA` | 회로는 실패를 쌓아 여는 대신 테스트가 강제로 연다 |
| T06 | 10,000P에 8,000P 요청 2건: 1건만 성공, 사용 가능 ≥ 0 | `PointAcceptanceTest.t06ConcurrentPointUseKeepsAvailableNonNegative` | 없음. 두 요청의 예약이 겹치도록 테스트가 맞춰 준다 |
| T07 | 포인트 예약 뒤 카드 거절: 예약 해제, USE 없음, FAILED | `PointAcceptanceTest.t07CardDeclineAfterReservationLeavesNoUse` | 없음 |
| T08 | 취소 성공 뒤 응답 유실: CANCELING, 조회 뒤 CANCELED, 복원 1회 | `CancelAcceptanceTest.t08aCancelResponseLost`, `PointAcceptanceTest.t08bLostCancelResponseRestoresExactlyOnce` | 카드 단독(t08a)과 카드+포인트(t08b)로 나눠 확인한다. 복원 1회는 t08b가 본다 |
| T09 | 누락·중복·100원 차이: 단계별 이슈, 예정일 전 대기 구분 | `SettlementAcceptanceTest`의 `t09a_noDepositWaitsUntilExpectedDateThenOpens`, `t09b_depositShortBy100WaitsThenOpens`, `t09c_droppedAcquisitionWaitsThenOpens`, `t09d_duplicateAcquisitionRowIsReported`, `t09e_omittedTransactionRowIsExternalMissing`, `t09f_duplicatedDepositRowCountsOnce` | 100원 차이는 입금액 부족으로 넣는다. 같은 입금 행의 중복(t09f)은 이슈를 내지 않고 한 번만 센다 |
| T10 | 처리 중 프로세스 종료 뒤 재실행: 누락·중복 0, 같은 스냅샷 해시 | `CloseSettlementJobTest.resumeAfterFirstChunkGivesSameRunAndHash`, `resumeFromEveryInterruptionPoint`, `SettlementAcceptanceTest.t10c_preparedRunBlocksDailyJobsUntilResumed`, `ImportSourceFileJobTest.reopenedFileInterruptedAfterFirstChunkStaysLoadingAndIsResumed` | 마감 테스트는 마감 단계를, 적재 테스트는 적재 도중을 예외로 끊는다. 프로세스 종료는 [5c 측정](performance/phase5c-settlement-batch.md)의 B-6·B-6a에서 적재·대사·마감 도중 `SIGKILL`해, 끊지 않은 실행과 차이가 없음을 확인했다 |
| T11 | 정책 변경 뒤 과거 마감 조회: 결과 불변, 조정은 새 이력 | `SettlementAcceptanceTest`의 `t11a_closedRunSurvivesRetroactivePolicy`, `t11b_registeredPolicyBlocksCloseUntilReconciled`, `t11c_depositShortIsAdjustedClosedAndConfirmedLater`, `t11d_closedIssueReopensWhenAmountChanges` | 정책 변경 전후의 마감 조회 API 응답을 통째로 견주지는 않는다. 회차 행, 해시, 지급 그룹의 정책 버전과 수수료율을 견준다. 조정의 새 회차 기록은 t11c가 본다 |

## 4. 부하·복구·배치 측정

아래 수치는 개발용 노트북 한 대와 Docker의 MySQL에서 잰 값이며 운영 성능이 아니다. 개선 전 값은 1회 측정이다.

장애는 결제사 A 한 곳에만 걸었다. "1분 내 확정"의 대상은 장애를 푸는 순간 미확정이던 A의 승인 시도다(5분 장애는 회차마다 56건). 그 뒤에 들어온 결제와 B의 승인은 넣지 않는다. 그 가운데 결제사에 결과가 있는 거래만 센다. 장애를 푼 시각과 결제사가 결과를 기록한 시각 중 늦은 쪽부터 잰다. 전체 정지에서는 56건 중 13\~14건이 결제사에 기록이 없어 빠졌고, 이 건들은 유효 기한(5분)이 지난 뒤의 조회에서 미처리로 확정됐다. 시도를 만든 때부터 300.5\~556.5초(약 5분\~9분 17초)가 걸렸다. 보냈는지 확실하지 않아 조회가 계속 "기록 없음"일 때의 이야기다. 연결 실패처럼 보내지 않은 것이 확실하고 우회할 결제사도 없으면 보통 그 자리에서 실패로 끝난다(`PaymentNotSentTest`).

| 항목 | 결과 | 근거 |
|---|---|---|
| 정상 결제 API p95(카드 단독, Mock 지연 100ms. 10/50/100 TPS, 3회 중앙값) | 176.2 / 123.3 / 126.4ms(목표 500ms 이하) | [5d](performance/phase5d-payment-load-recovery.md) |
| A의 30초·2분·5분 응답 유실, 푸는 순간 미확정인 건의 1분 내 확정 | 9회 모두 100%. 5분 장애(56건)의 개선 전은 32.1%(18건) | [5d](performance/phase5d-payment-load-recovery.md) |
| A의 전체 정지 5분. 미확정 56건 중 결과가 있는 42~43건의 1분 내 확정 | 97.7%, 97.7%, 100%(목표 95%, 여유가 작다) | [5d](performance/phase5d-payment-load-recovery.md) |
| 중복 승인·원장 불일치 | 46회 모두 검산 통과 | [5d](performance/phase5d-payment-load-recovery.md) |
| 정산 10만 건, 원천 파일 적재부터 마감까지 | 중앙값 56.06초(목표 600초) | [5c](performance/phase5c-settlement-batch.md) |

### 채널 격리 (Phase 6a)

승인 한도(결제사마다 20건)에 매장 몫 4를 남기는 설정의 전후 비교다. 결제사 응답 300ms, 온라인 초당 150건(과부하), 매장 5건이고 각 3회 합이다. **설정은 기본 꺼짐이다**([ADR 0011](adr/0011-reserve-slots-for-pos.md)).

| 항목 | 끔 | 켬 | 근거 |
|---|---|---|---|
| 매장의 한도 실패 | 486건 / 1,802건(27.0%) | 0건 / 1,801건 | [6a](performance/phase6a-channel-isolation.md#2단계-전후-비교) |
| 온라인 `PAID` | 44,737건 | 37,219건(−16.8%) | [6a](performance/phase6a-channel-isolation.md#대가) |
| 회귀 확인(지연 100ms, 온라인 200건, 1회)의 온라인 한도 실패 | 0건 | 15건 / 24,001건(0.06%) | [6a](performance/phase6a-channel-isolation.md#회귀-확인) |

- 다섯 판정 가운데 "회귀 없음"이 거짓이다([결론](performance/phase6a-channel-isolation.md#결론)).
- 22회 모두 검산을 통과했고 중복 승인, 원장 불일치, 격리는 0건이다.

## 5. 실패에서 고친 것

측정값의 조건은 4절과 같다. 노트북 한 대의 값이며 운영 성능이 아니다.

### 5.1 5분 응답 유실 뒤 1분 내 확정 32.1% → 100%

- **증상:** 결제사 A의 응답이 5분 사라진 뒤, 결제사가 살아나도 1분 안에 확정된 비율이 32.1%(18/56, 1회)였다. 56건은 장애를 푸는 순간 미확정이던 A의 승인 시도다.
- **원인:** 당시에는 장애가 길수록 다음 조회까지 남은 시간이 길었고, 결제사가 살아나도 그 조회를 앞당기지 않았다. 당시에는 복구 스레드가 하나라 응답 없는 결제사의 조회가 다른 작업도 늦췄다.
- **고친 방법:** 조회 간격은 그대로 두고, 결제사가 살아난 것을 알면 밀린 조회를 앞당긴다. 결제사마다 30초 간격의 확인 조회를 하고 작업자를 결제사별로 나눴다.
- **다시 확인:** 같은 장애를 3회 재서 모두 100%였다. 응답 유실 9회(30초·2분·5분)는 장애를 푸는 순간 실행할 작업이 밀려 있어 확정까지 걸린 시간의 p95가 2.4초 이하였다. 밀린 작업이 없는 한 건짜리 시험은 12.3~21.9초였다.
- 근거: [5d 측정](performance/phase5d-payment-load-recovery.md), [결정 기록](spec/decisions.md#phase-5d-부하복구-결정-2026-12-27), [5d 설계](superpowers/specs/2026-12-27-phase5d-load-recovery-design.md)(원인)

### 5.2 InnoDB 통계가 0행일 때 실행 계획이 나빠짐

- **증상:** 건별 조회를 고친 뒤의 첫 10만 건 실행에서 대사가 49.64초 걸렸다(lease 간격 34.25초). 같은 구조의 예비 실행은 13.0초였다.
- **원인:** 대량 적재 직후 통계가 아직 0행이면 묶음 `IN` 조회가 테이블 전체나 결제사 접두를 훑었다.
- **고친 방법:** 있는 인덱스를 `FORCE INDEX`와 조인 순서로 지정했다. 대가는 조회가 인덱스 이름에 묶이는 것이다.
- **다시 확인:** 3회가 12.8~13.7초였다. `BatchPlanTest`가 통계를 0으로 만들고 `EXPLAIN`을 검사한다.
- 근거: [5c 측정](performance/phase5c-settlement-batch.md#측정하다-찾은-것), [결정 기록](spec/decisions.md#phase-5c-배치-결정-2026-12-27)

### 5.3 정산 10만 건의 건별 조회

- **증상:** 개선 전 대사가 1,206초였고, 마감은 약 10시간으로 추정됐다(추정).
- **원인:** 거래마다 따로 조회하고 썼다. 대사는 거래 1건당 SQL 33.5문장이었다.
- **고친 방법:** 500건씩 묶어 읽고, 많이 생기는 행은 여러 행 `INSERT`로 넣었다. 판정 규칙은 Java에 그대로 뒀다.
- **다시 확인:** 대사 중앙값 13.63초, 마감 11.04초. 4천 건에서 개선 전후의 비교 대상이 모두 같았다.
- 근거: [5c 측정](performance/phase5c-settlement-batch.md), [결정 기록](spec/decisions.md#phase-5c-배치-결정-2026-12-27)

### 5.4 반영에 실패한 복구 작업 하나가 처리 한도를 다 씀

- **증상:** 한 번의 복구 실행에서 같은 작업을 10회 다시 선점했다. 다른 결제의 복구가 막혔다.
- **원인:** 당시에는 반영에 실패한 작업을 다시 예약하지 않았다. 잠금 대기(InnoDB 기본 50초)가 작업 lease(30초)보다 길면 lease가 끝나 다시 첫 후보가 됐다.
- **고친 방법:** 한 실행에서 이미 선점한 작업은 후보에서 뺐다. 그 뒤 단계에서 반영 실패를 기록해 5초, 15초 뒤로 재예약하고 3회째에는 격리하도록 더했다.
- **다시 확인:** `RecoveryWorkerTest.expiredFailedTaskDoesNotStarveOtherDueTasks`는 실패한 작업이 한 번만 선점되고 다른 결제는 PAID가 되며, 실패한 작업은 5초 뒤로 재예약되는 것을 확인한다. 지금은 재예약만으로도 이 결과가 나오므로 후보 제외를 따로 고정하지는 않는다. 제외 목록을 받은 선점이 그 작업을 건너뛰는 것은 `ProviderRecoveryTest.excludedTasksAreSkipped`가 본다.
- 근거: [2a 결정 기록](spec/decisions.md#phase-2a-복구-결정-2026-12-19)(당시 원인), [2b 결정 기록](spec/decisions.md#phase-2b-취소-결정-2026-12-19)(재예약과 격리)

## 6. 검증하지 않은 것과 한계

**환경**

- 운영 환경의 성능은 모른다. 모든 측정은 노트북 한 대의 값이고 부하 도구도 같은 기계에서 돌았다. 일부 회차는 배터리로 쟀다.
- 실제 결제사와 연동하지 않았다. 결제사는 이 저장소의 Mock이다.
- 앱을 여러 대 띄운 상태는 재지 않았다.
- 측정은 CI에서 돌지 않는다. 시간이 느려지는 회귀는 자동으로 잡히지 않는다.

**결제와 복구**

- 지연 100ms에서는 온라인 초당 300건을 걸자 약 250건만 처리하며 DB 커넥션 풀(10개)이 먼저 막혔다(무효 회차라 병목의 근거로만 쓴다). 풀을 늘렸을 때의 한계 처리량은 찾지 않았다.
- 매장 몫의 전후 비교는 결제사 응답이 300ms로 느릴 때의 결과다. 지연 100ms에서 풀이 막히는 부하의 격리, 4가 아닌 매장 몫, 매장이 몰리는 경우, 포인트를 쓰는 결제는 재지 않았다.
- 전체 정지 5분에서 늦은 세 건이 모두 1분을 넘으면 93%로 목표에 못 미친다(계산).
- 부분 장애에서 회로가 열리지 않으면 미확정이 쌓여 1분을 넘을 수 있다.
- 취소의 1분 내 확정 비율은 재지 않았다.
- 알림 `RecoveryStuck`, `RecoveryClaimFailing`, `PaymentApiSlow`는 실측에서 켜지는 것을 확인하지 않았다. `ConnectionPoolExhausted`는 Phase 6a의 온라인 초당 300건에서 켜지는 것을 봤다.
- "기록 없음"을 미처리로 확정하는 것은 결제사의 승인 기록이 끊김 없이 보존된다는 전제 위에 있다. 기록이 유실되거나 승인 전 시점으로 복원되면, 유효 기한(5분)이 지난 조회가 실제 승인을 찾지 못해 FAILED로 확정하고 재결제를 허용한다. 이때 이중 승인이 될 수 있다. 의심되면 복구 작업자와 신규 결제를 멈추고 기록을 대조해야 한다([결정 기록](spec/decisions.md#phase-2a-복구-결정-2026-12-19)).

**정산**

- 10만 건을 넘는 규모는 확인하지 않았다. 그룹 하나는 한 트랜잭션이라 수십만 건이면 1분을 넘을 수 있다.
- 청구 전송 단계(①)는 1회만 쟀다(829.85초).

측정의 전체 한계는 [5d](performance/phase5d-payment-load-recovery.md#한계), [5c](performance/phase5c-settlement-batch.md#한계), [6a](performance/phase6a-channel-isolation.md#한계) 문서에 있다.

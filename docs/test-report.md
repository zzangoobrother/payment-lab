# 테스트 리포트

무엇을 확인했고 무엇은 확인하지 않았는지를 적은 문서다. 개인 프로젝트이며 결제사는 Mock이다. 불변식 I-01\~I-06은 설계 제안서 p.4, 시나리오 T01\~T11은 설계 제안서 p.18의 항목이다.

## 1. 결론

| 항목 | 값 |
|---|---|
| 자동 테스트 | 2,478건(앱 2,211건, mock-gateway 163건, order-service 104건). 실패 0, 오류 0, 건너뜀 0 |
| 실행 | 2027-01-02 01:41~01:51, 커밋 `aa109e3`의 내용. 그 뒤로 코드는 바뀌지 않았다(문서만 바뀌었다) |
| 앞 실행의 실패 | 2026-12-31 23:58의 전체 실행(커밋 `dbe5a57`, 2,035건)에서 포인트 적립의 동시 요청 테스트 1건이 DB 교착으로 실패했다. 원인을 찾아 `2264219`에서 고쳤다([결정 기록](spec/decisions.md) "포인트 적립 교착 수정") |
| 명령 | `./gradlew test` |
| 측정 도구의 파이썬 테스트 | `bench/payment` 166건, `bench/settlement` 60건 통과(2027-01-02) |

- I-01\~I-06과 T01\~T11에 이어지는 테스트가 있다. 다만 명세의 조건을 일부만, 또는 다른 방법으로 확인한 곳이 있다(2, 3절).
- 프로세스를 강제로 끝내는 시험은 자동 테스트에 없다. 5c·5d·6b·6c의 측정에서 확인했다.
- 부분 취소(Phase 6b)와 주문 반영(Phase 6c)의 테스트 대응은 2절 끝의 표에 있다.

## 2. 불변식

용어: Leg는 결제를 수단(카드, 포인트)별로 나눈 한 몫이다. lease는 작업 하나를 한 실행이 잠시 맡아 두는 기한이다. SENDING은 결제사에 보내기로 저장했고 결과를 아직 반영하지 않은 상태, UNKNOWN은 결과를 모르는 상태다. 회로 OPEN은 실패가 잦은 결제사로 새 승인을 보내지 않는 상태다.

표의 테스트는 `클래스.메서드`다. "지키는 곳"의 소문자 이름은 DB 제약이다.

| 불변식 | 지키는 곳 | 검증하는 테스트 |
|---|---|---|
| I-01 요청 금액 = Leg 금액 합. 모든 금액은 양수 KRW 정수 | `Payment.start`, 설정 `accept-float-as-int: false`, `chk_payment_amount`, `chk_payment_leg_amount` | `PaymentTest.rejectsLegSumMismatch`, `rejectsNonPositiveLegAmount`, `legSumOverflowIsAmountMismatch`, `PaymentServiceIntegrationTest.amountMismatchCreatesNothing`, `MoneyTest.rejectsNegativeValue`, `PaymentApiTest.fractionalAmountIsRejected` |
| I-02 PAID면 모든 Leg가 승인·사용 확정이고 합계가 결제액과 같다 | `Payment.markPaid`, `CardLedgerEvidence` | `PaymentTest.markPaidRequiresAllLegsApprovedAndSumEqualsAmount`, `markPaidRejectsDuplicateOrMissingLeg`, `rejectsInvalidApprovalEvidence`, `CardLedgerEvidenceTest.cardLedgerEvidenceKeepsAttemptChecks`, `PointPaymentTest.pointOnlyPaymentIsPaidInOneTransaction` |
| I-03 Leg 누적 취소액 ≤ 승인액. CANCELED면 순결제액 0 | `Payment.completeCancel`, `chk_payment_leg_canceled_amount`, `uk_payment_entry_leg_action_cancel` | `PaymentTest.completeCancelRequiresCancelEqualToShareAndLedgerSumPerLeg`, `completeCancelRejectsMissingCancellation`, `SchemaConstraintTest.canceledAmountCannotLeaveLegAmount`, `CancellationControllerTest.cancelBeyondRemainingIsConflict`, `concurrentPartialCancelsNeverExceedOriginal`, `PointAcceptanceTest.t08bLostCancelResponseRestoresExactlyOnce` |
| I-04 총 잔액 = 원장 합. 사용 가능 = 총 잔액 − 예약 ≥ 0 | 계정 행 잠금, `chk_point_account_amounts` | `PointAcceptanceTest.t06ConcurrentPointUseKeepsAvailableNonNegative`, `t07CardDeclineAfterReservationLeavesNoUse`, `t08bLostCancelResponseRestoresExactlyOnce`(셋 다 `PointInvariants.check` 호출), `PointSchemaTest.accountReservedAboveBalanceIsRejected` |
| I-05 같은 명령·외부 참조는 원장에 최대 1회. UNKNOWN은 새 승인의 근거가 아니다 | `uk_idempotency_scope_operation_key`, `uk_payment_entry_source_ref`, `uk_point_ledger_ref_action`, `uk_payment_attempt_provider_request`, 주문 행 잠금 | `PaymentConcurrencyAcceptanceTest.t01_sameKeyConcurrent20Requests`, `SchemaConstraintTest.duplicateSourceRefIsRejected`, `duplicateIdempotencyKeyIsRejected`, `PointSchemaTest.duplicateUseLedgerForSameLegIsRejected`, `PaymentServiceIntegrationTest.newPaymentRejectedWhileUnknown`, `RecoveryAcceptanceTest.t03_responseLostIsRecoveredToPaid` |
| I-06 확정한 정산 스냅샷은 고치지 않고 변화는 조정으로 남긴다 | 항목·라인·조정 엔티티의 `updatable = false`, `uk_settlement_item_source_ref` | `SettlementAcceptanceTest.t11a_closedRunSurvivesRetroactivePolicy`, `t11c_depositShortIsAdjustedClosedAndConfirmedLater`, `CloseSettlementJobTest.adjustmentDoesNotChangeTargetItemOrItsRunHash`, `staleRunCannotWriteAfterNewRunClosed`, `InsertOnlyEntitiesTest.insertOnlyEntitiesHaveNoUpdatableColumnOrMutator`, `SettlementSchemaTest.sameSourceRefCannotBeItemTwice` |

확인의 빈 곳은 다음과 같다.

- **I-01:** Leg 합이 요청 금액과 같다는 조건은 코드만 지킨다. 금액 `CHECK` 두 개를 DB에 직접 어겨 보는 테스트는 없다.
- **I-02:** DB 제약은 없고 코드가 지킨다.
- **I-03:** 앱의 누적 취소액이 원장의 합과 같다는 것은 DB 제약이 아니고 코드가 지킨다. 승인액보다 큰 취소는 Mock의 판정과 DB의 `CHECK`로 확인한다. 앱 API는 품목만 받으므로 승인액을 넘는 요청 자체를 만들 수 없다.
- **I-04:** 원장 합과 잔액이 같다는 등식은 DB 제약이 아니다. 테스트가 정해 둔 회원 한 명에 대해 확인한다.
- **I-05:** `uk_payment_attempt_provider_request`를 DB에 직접 어겨 보는 테스트는 없다.
- **I-06:** DB는 `UPDATE`를 막지 않는다. 앱의 코드 구조와, 저장된 행에서 해시를 다시 계산해 견주는 테스트로 지킨다.

### 부분 취소 (Phase 6b)

번호는 [6b 설계](superpowers/specs/2027-01-01-phase6b-partial-cancel-design.md) 6.1의 것이다. 용어: 확정본은 결제할 때 품목별 카드·포인트 부담액을 확정해 저장한 것이고, 취소 건은 고객 취소 한 번의 기록(`payment_cancel`)이다.

| 번호 | 확인한 것 | 검증하는 테스트 |
|---|---|---|
| C-1 | 예시 주문의 배분, 품목 하나의 취소 금액 | `QuoteAllocatorTest.splitsCouponAndPointsByPayableAmount`, `QuotePaymentTest.cardAndPointPaymentStoresQuote`, `PartialCancelTest.cancelingOneItemCancelsExactlyItsShares` |
| C-2 | 무작위 주문 1,000건에서 몫이 0 이상이고 합이 맞는다 | `QuoteAllocatorTest.keepsInvariantsOnRandomOrders` |
| C-3 | 주문 가격이 바뀌어도 확정본으로 환불 | `PartialCancelTest.refundFollowsTheQuoteEvenIfItemPricesChange` |
| C-4 | 같은 품목을 다른 키 20개로 동시에 요청해도 취소 1건 | `PartialCancelAcceptanceTest.sameItemWithTwentyKeysIsCanceledOnce` |
| C-5 | 다른 품목을 동시에 취소해도 모두 완료되고 합이 맞는다 | `PartialCancelAcceptanceTest.differentItemsCanceledConcurrentlyAllComplete` |
| C-6 | 둘째 취소의 응답 유실을 복구가 한 번만 확정 | `PartialCancelTest.lostResponseOfSecondPartialCancelIsRecoveredOnce` |
| C-7 | 결제사에 닿지 않은 취소는 `NOT_PROCESSED`, 새 키로 다시 | `PartialCancelTest.secondCancelThatNeverReachedProviderIsClosedAndCanBeRetried` |
| C-8, C-9 | 둘째 취소의 거절은 첫 취소를 바꾸지 않고, 같은 키 재생은 각자의 결과 | `PartialCancelTest.rejectedSecondCancelKeepsTheFirstAndReplaysKeepTheirResults` |
| C-9a | 복구가 먼저 확정해도 최초 요청은 자기 취소 건의 결과 | `PartialCancelTest.firstRequestReportsItsOwnPartialCancelWhenRecoveryWins`, `firstRequestReportsItsOwnCancelWhileTheNextOneIsInProgress` |
| C-10 | 만료가 늦은 적립분부터 나눠 복원하고 만료분은 만료 | `PointReservationServiceTest.restoresInThreePartsLatestExpiryFirst`, `RestoreAllocatorTest.restoresLatestExpiryFirst` |
| C-11 | 일부 취소 뒤 본문 없는 취소는 남은 것만 | `PartialCancelTest.cancelWithoutBodyCancelsOnlyWhatIsLeft` |
| C-12 | 카드 몫이 0이면 결제사 호출 없이 완료, 회로가 열려도 된다 | `PartialCancelTest.itemsOfPointOnlyPaymentAreCanceledLocally`, `openCircuitBlocksOnlyItemsWithCardShare` |
| C-12a | 카드나 포인트가 먼저 다 취소되는 순서 | `PartialCancelTest.pointLegFinishesFirst`, `cardLegFinishesFirst` |
| C-12b | 남아 있는 낼 금액 0인 품목은 마지막 취소에 함께, 혼자는 422 | `PartialCancelTest.freeItemIsCanceledWithTheLastPaidItem`, `CancelPlannerTest.lastPaidItemTakesFreeItemsWithIt`, `row5OnlyFreeItemsHaveNothingToCancel` |
| C-13 | DB 제약이 겹친 취소, 중복 완료, 중복 원장·복원을 막는다 | `SchemaConstraintTest.canceledAmountCannotLeaveLegAmount`, `onlyOneCancelInProgressPerPayment`, `lineCanBeCompletedOnlyOnce`, `oneEntryPerCancel`, `onlyOneCompensationEntryPerLeg`, `onePointRestorePerCancelAndLot`, `restoredAmountCannotLeaveReservedAmount` |
| C-14 | 판정 표의 응답, 멱등 행의 유무, 품목 이름의 대소문자 | `CancelPlannerTest.row4UnknownItemIsRefusedAndRefsAreCaseSensitive`, `PartialCancelApiTest.rowsAfterStartFollowTheDecisionTable`, `refusalsBeforeStartLeaveNoIdempotencyRow`, `rejectionAfterStartKeepsTheIdempotencyRow`, `sameKeyFinishedWhileWaitingIsReplayedInsteadOfRefused` |
| C-15 | 매입 전·후 부분 취소, 나눠서 전액 취소의 청구와 지급, 마감 | `SettlementAcceptanceTest.c15_partialCancelBeforeAcquisitionStillClaimsTheRest`, `c15_partialCancelAfterAcquisitionIsRefunded`, `c15_stepwiseFullCancelBeforeAcquisitionIsNetted`, `c15_mixedCancelsReconcileThroughDepositAndClose` |
| C-15a, C-15b | 매입 응답 유실 뒤 전액 취소는 상계하지 않는다. 환불만 있는 날은 `NEGATIVE_PAYOUT` | `SettlementAcceptanceTest.c15a_lostPurchaseResponseIsNotNetted`, `c15b_refundOnlyDayOpensNegativePayout` |
| C-15c | 매입 전 부분 취소한 날의 일별 체인(청구 기한 안과 밖) | `DailyChainWorkerTest.deferredRefundIsSubmittedAgainBeforeTheChainMovesOn`, `refundStillDeferredAtTheDeadlineIsClaimedOnALaterDay` |
| C-16 | `CANCELING`이 남으면 V15가 실패하고, 기존 값을 채운다 | `V15MigrationTest.cancelingPaymentBlocksMigration`, `canceledLegsAreBackfilled`, `restoredReservationsAreBackfilled`, `existingEntriesKeepUniqueness` |
| C-17 | 품목 없는 결제, 전액 취소, 보상 취소는 그대로 | `QuotePaymentTest.orderWithoutItemsStoresNoQuote`, `CancelServiceIntegrationTest.fullCancelCreatesOneCancelRecord`, `compensationHasNoCancelRecord`, `closedKeyStaysRejected`, `PayloadHasherTest.cancelHashWithoutItemsIsUnchanged` |
| 추가 | 잘못된 본문(multipart, 폼, 서로게이트)을 전체 취소로 읽지 않는다 | `PartialCancelAcceptanceTest.multipartBodyWithLengthIsRejected`, `chunkedMultipartBodyIsRejected`, `formBodyIsRejected`, `CancelRequestTest.drainedFormBodyOfUnknownLengthIsRejected`, `unpairedSurrogateItemRefIsRejected` |
| 추가 | 정산의 조회가 전액 취소 판정에서 대상 Leg만 읽는다 | `BatchPlanTest.fullCancelsByLegReadOnlyThoseLegs` |

### 주문 반영 (Phase 6c)

번호는 [6c 설계](superpowers/specs/2027-01-01-phase6c-order-outbox-design.md) 6.1의 것이다. `order-service`의 클래스에는 (주문)을 붙였다.

| 번호 | 확인한 것 | 검증하는 테스트 |
|---|---|---|
| O-1, O-2 | 결제 완료와 취소 완료의 모든 확정 경로가 이벤트를 남긴다 | `PaymentEventRecorderTest.paidPaths`, `cancelPaths`, `cancelPathsWithoutCardShare`, `cancelPathsWithoutItems`, `lastCancelPathIncludesFreeItem` |
| O-3 | 실패, 보상 취소, 거절·미처리 취소, 등록되지 않은 주문, V16 전 결제는 이벤트가 없다 | `PaymentEventRecorderTest.noEventForFailedOrCompensatedPayment`, `noEventForRejectedOrNotProcessedCancel`, `noEventForUnregisteredOrder`, `noEventForPaymentStartedBeforeMigration` |
| O-4 | 이벤트 저장이 실패하면 확정도 롤백 | `PaymentEventRecorderTest.insertFailureRollsBackAndRecoveryConfirms`, `insertFailureRollsBackPointOnlyPayment`, `insertFailureRollsBackCancelWithoutCardShare` |
| O-5 | 동시에 선점해도 한 작업자만 보내고 결제마다 순번대로 | `OutboxClaimTest.concurrentClaims`, `OutboxSenderTest.concurrentSendersKeepOrderPerPayment` |
| O-6 | 반영 뒤 응답 유실에도 한 번만 | `OrderOutboxAcceptanceTest.lostResponseIsAppliedOnce` |
| O-7, O-7b | 선점을 잃은 작업자의 늦은 결과는 무시 | `OutboxSenderTest.lateResultsAreIgnored`, `OpsOutboxApiTest.lateSuccessAfterRetryIsIgnored` |
| O-7a | DB 오류 뒤에도 작업자가 돈다 | `OutboxSenderTest.databaseErrorIsRetried`, `OutboxSchedulerTest.keepsRunningAfterExceptions` |
| O-8, O-9 | 격리되거나 계속 실패하는 이벤트가 다른 결제를 막지 않는다 | `OutboxClaimTest.blockedEventsDoNotStarveOthers`, `OutboxSenderTest.poisonDoesNotBlock`, `severalFailingEventsDoNotBlockOthers`, `OpsOutboxApiTest.retriedParkedEventReleasesTheNextOnes` |
| O-10 | 주문 서비스가 멈춰도 결제와 취소가 된다 | `OrderOutboxAcceptanceTest.paymentContinuesWhileOrderServiceIsDown` |
| O-11, O-12 | 중복 수신은 한 번만, 맞지 않는 이벤트는 거절 | (주문) `PaymentEventApiTest.duplicateIsAppliedOnce`, `sameIdDifferentBody`, `rejectionsLeaveOrderUnchanged`, `sameIdOrPaymentOnOtherOrder`, `PaymentEventRulesTest` |
| O-13 | 등록 응답 유실, 이벤트가 등록 응답보다 먼저 | (주문) `OrderRegistrationFlowTest.lostResponseThenRetry`, `eventBeforeRegistrationResponse`, `PaymentEventApiTest.paidAfterLostRegistrationResponse` |
| O-14 | 동시 요청, 다른 내용, 기존 SQL 주문과 같은 번호 | `OrderRegistrationApiTest.concurrent`, `conflicts`, `existingSqlOrderIsAlwaysDifferent`, (주문) `OrderRegistrationFlowTest.concurrentSameRef`, `OrderOutboxAcceptanceTest.conflictingLegacyOrder` |
| O-15 | 비밀값 없음·틀림·중복 헤더는 401 | `OrderRegistrationApiTest.tokens`, `emptyConfiguredTokenRejectsEverything`, (주문) `OrderApiTest.tokens`, `PaymentEventApiTest.tokens` |
| O-16, O-16a | 전송 주소가 없으면 저장만, 주문 DB를 되돌린 뒤 재전송 | `OutboxDisabledTest.eventsAreStoredWithoutSender`, `OrderOutboxAcceptanceTest.restoredOrderDatabase` |
| O-17 | 실제 두 앱으로 등록 → 결제 → 부분 취소 → 전액 취소 | `OrderOutboxAcceptanceTest.orderFollowsPayment` |
| O-18 | 기존 데이터에 V16 적용 | `V16MigrationTest.existingRowsAreKeptAndNoEventIsCreated` |
| 추가 | 전송을 기다리는 동안 커넥션을 쥐지 않는다 | `OutboxSenderTest.holdsNoConnectionWhileSending` |
| 추가 | 컨트롤러 인자에 이름을 적었다(아래 5.7) | 세 모듈의 `HandlerArgumentNameTest` |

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
| 부분 취소 900개 도중 앱 `SIGKILL`(결제 300건, 동시 10, 3회) | 품목마다 완료된 취소 정확히 1건, 초과 취소·합계 불일치·포인트 중복 복원 0건 | [6b](performance/phase6b-partial-cancel.md#강제-종료-실험) |
| 정산 회귀(전액 취소만 있는 입력). 바꾸기 전과 뒤의 결과 대조 | 4,000건 `normal`·`mismatch` 차이 0 | [6b](performance/phase6b-partial-cancel.md#결과-대조) |
| 같은 조건의 10만 건 ②~⑥ 중앙값(각 3회) | 53.25초 → 53.39초(1.003배, 기준 1.2배). 차이는 확인되지 않았다 | [6b](performance/phase6b-partial-cancel.md#10만-건의-시간) |
| 취소 도중 앱 `SIGKILL`, 주문 반영(Outbox, 3회) | 이벤트 1,200건 누락·중복 반영 0. 비교용 직접 전송의 유실도 0 | [6c](performance/phase6c-order-outbox.md#강제-종료-실험) |
| 주문 서비스 30초 중단(각 3회) | 반영되지 않은 결제: 직접 전송 3,175~3,186건(약 21%), Outbox 0 | [6c](performance/phase6c-order-outbox.md#주문-서비스-중단-실험) |
| 주문 반영의 비용(초당 100건, 3회 중앙값) | p95 133.8ms → 148.4ms(1.11배), 결제당 커넥션 3.05 → 4.65 | [6c](performance/phase6c-order-outbox.md#비용) |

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

### 5.5 부분 취소하면 남은 금액이 청구되지 않음

- **증상:** 카드 65,000원에서 26,000원을 취소하고 정산하면 매입 청구가 통째로 상계돼 남은 39,000원이 청구되지 않았다. 부분 취소를 만들면서 정산을 고치기 전에 테스트로 먼저 재현했다.
- **원인:** 정산이 "취소 원장이 있다"를 "전액 취소됐다"로 읽었다. 전액 취소만 있을 때는 같은 말이었다.
- **고친 방법:** `CANCEL` 원장의 합이 승인 금액과 같을 때만 전액 취소로 본다.
- **다시 확인:** `SettlementAcceptanceTest.c15_partialCancelBeforeAcquisitionStillClaimsTheRest`에서 매입 65,000원과 환불 26,000원이 모두 접수된다.
- 근거: [6b 측정 결과](performance/phase6b-partial-cancel.md#정산에서-빠지던-39000원)

### 5.6 multipart 본문의 품목 취소가 전액 취소가 됨

- **증상:** 품목 하나를 고른 `multipart/form-data` 취소 요청이 전액 취소로 실행됐다. 병합 전 검토에서 실제 HTTP 요청으로 찾았다.
- **원인:** 프레임워크의 multipart 처리가 컨트롤러보다 먼저 본문을 읽어, 취소 API에는 빈 본문(전부 취소)으로 보였다.
- **고친 방법:** multipart 처리를 끄고(`spring.servlet.multipart.enabled: false`), 0바이트여도 multipart거나 길이가 있는 요청은 400으로 거절한다.
- **다시 확인:** `PartialCancelAcceptanceTest.multipartBodyWithLengthIsRejected`, `chunkedMultipartBodyIsRejected`.
- 근거: [결정 기록](spec/decisions.md) "Phase 6b 부분 취소 결정"

### 5.7 앱을 다시 띄운 직후의 겹친 요청이 500

- **증상:** 6c의 강제 종료 실험 1차(직접 전송과 Outbox 각 1회차)에서, 다시 띄운 직후 취소 요청 하나가 500을 받아 결제 쪽 검산에 걸렸다.
- **원인:** Spring Framework 7.1.0 `MethodParameter.getParameterName()`의 경합이다. 한 스레드가 이름을 채우는 사이에 다른 스레드가 `null`을 받는다. `@PathVariable long id`처럼 이름을 적지 않은 인자에서, 앱이 뜨고 처음 몰린 요청이 겹칠 때만 생긴다. 6c 전부터 있었다.
- **고친 방법:** 세 모듈의 컨트롤러 인자 19곳에 이름을 직접 적어 그 경로를 타지 않게 했다.
- **다시 확인:** 네 실험을 모두 다시 했고 로그에 이 예외가 없었다. 드문 경합이라 로그에 없다는 것만으로는 증거가 아니고, 그 경로를 타지 않는다는 것이 근거다. `HandlerArgumentNameTest`가 이름을 빠뜨리면 실패한다.
- 근거: [6c 측정](performance/phase6c-order-outbox.md#1차-측정과-찾은-버그)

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

**부분 취소**

- 앞 취소의 결과를 모르는 동안 같은 결제의 다음 취소는 409다. 기다리는 시간과 409의 비율은 재지 않았다.
- 강제 종료는 클라이언트가 완료 응답을 받은 품목이 3분의 1을 넘은 한 시점에서만, 앱 한 대로, "저장한 뒤 답을 늦춤" 장애 하나만 넣어 했다.
- 커밋 뒤 결제사에 닿기 전에 죽은 취소는 3회 모두 없었다. `NOT_PROCESSED`로 닫고 새 키로 다시 취소하는 경로는 자동 테스트로만 확인했다.
- 품목 저장으로 늘어난 결제 쓰기의 비용, 부분 취소가 섞인 정산의 시간, 청구 단계(①)의 시간은 재지 않았다.
- 결제사의 부분 취소 계약은 Mock의 것이다. 앱 밖에서 원거래가 일부만 취소되면 취소 조회로는 알 수 없고 승인 대사에서 드러난다.

**주문 반영**

- 주문 서비스가 죽지 않고 느리기만 한 경우, 두 서비스가 함께 죽는 경우, MySQL 장애는 재지 않았다.
- 결제 앱을 여러 대 띄운 전송은 확인하지 않았다. 한 앱에서 여러 스레드가 겹쳐 선점하고 보내는 것만 자동 테스트로 확인했다.
- 알림 `OutboxStuck`, `OutboxParked`가 Prometheus에서 켜지는 것은 실측하지 않았다.
- 주문이 먼저 취소·만료되는 경우, 두 DB 서버의 분리, 보낸 이벤트의 정리는 만들지 않았다.

**정산**

- 10만 건을 넘는 규모는 확인하지 않았다. 그룹 하나는 한 트랜잭션이라 수십만 건이면 1분을 넘을 수 있다.
- 청구 전송 단계(①)는 1회만 쟀다(829.85초).

측정의 전체 한계는 [5d](performance/phase5d-payment-load-recovery.md#한계), [5c](performance/phase5c-settlement-batch.md#한계), [6a](performance/phase6a-channel-isolation.md#한계), [6b](performance/phase6b-partial-cancel.md#한계), [6c](performance/phase6c-order-outbox.md#재지-않은-것) 문서에 있다.

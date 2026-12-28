# payment-lab

결제 코어 학습 프로젝트. 카드·포인트 결제의 생성·조회 API를 만들고, 승인/거절/미확정 처리와 멱등 요청·주문 중복 차단을 실제 MySQL 9.7과 별도 프로세스 Mock Gateway로 검증한다.

Phase 2c까지 카드 전액 취소, 응답 유실 복구(승인·취소 조회), 멱등성과 동시 요청 제어, 반영 실패 작업의 격리와 운영자 재시도, Mock 장애 시나리오(지연·거절·보류·중단), 결제사별 라우팅·우회와 Circuit Breaker·Bulkhead 장애 격리 검증을 구현했다.

Phase 3에서 포인트 원장(적립·예약·사용·복원), 카드+포인트 복합결제와 포인트 단독 결제, 전액 취소 시 포인트 복원, 카드 승인 뒤 포인트를 확정할 수 없을 때의 보상 취소를 구현했다.

Phase 4a에서 Mock 결제사의 매입 접수와 원천 파일, 매입 청구 전송, 거래 내역·매입 결과 적재, 승인·매입 대사와 정산 운영 API를 구현했다([운영 안내](docs/operations.md)의 "정산 대사").

Phase 4b에서 Mock의 영업일 닫기와 지급 그룹, 지급 예정·은행 입금 적재, 수수료 정책, 입금 대사와 지급 그룹 조회를 구현했다.

Phase 4c에서 영업일 마감과 스냅샷 해시, 중단 후 재실행과 포기, 조정 기록, 수수료 정책의 적용 시작일, 이슈 수동 종결을 구현했다.

Phase 4d에서 일별 체인 스케줄과 따라잡기, 운영 API의 비동기 실행, 결제사 무응답 시 청구 작업 중단, 원천 파일 재검증을 구현했다.

Phase 5a에서 결제 API의 호출자 신원, 거래 소유권 검사, 회원별 멱등성 범위를 구현했다([운영 안내](docs/operations.md)의 "결제 API의 호출자").

Phase 5b에서 Prometheus 지표, 로컬 Grafana 대시보드, 알림 규칙을 구현했다([운영 안내](docs/operations.md)의 "지표와 알림 (Phase 5b)").

Phase 5c에서 정산 배치를 500건 묶음으로 바꿔 카드 원장 10만 건을 측정했다([측정 결과](docs/performance/phase5c-settlement-batch.md). 개발용 노트북의 값이며 운영 성능이 아니다). 측정 도구는 [bench/settlement](bench/settlement/README.md)에 있다.

Phase 5d에서 결제 부하와 복구 시간을 재고, 결제사가 살아나면 밀린 조회를 앞당기게 했다. 5분 응답 유실 뒤 1분 안에 확정된 비율은 개선 전 32.1%(1회)에서 개선 후 100%(3회)가 됐고, 전체 정지 5분은 97.7%, 97.7%, 100%로 목표 95%와의 여유가 작다([측정 결과](docs/performance/phase5d-payment-load-recovery.md). 개발용 노트북의 값이며 운영 성능이 아니다). 측정 도구는 [bench/payment](bench/payment/README.md)에 있다.

- 명세·확정 결정: [docs/spec/decisions.md](docs/spec/decisions.md)
- 구현 계획: [docs/superpowers/plans/2026-12-14-phase1-payment-core.md](docs/superpowers/plans/2026-12-14-phase1-payment-core.md)
- Phase 2b 구현 계획: [docs/superpowers/plans/2026-12-19-phase2b-cancel.md](docs/superpowers/plans/2026-12-19-phase2b-cancel.md)
- Phase 3 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-22-phase3-point-design.md), [계획](docs/superpowers/plans/2026-12-23-phase3-point.md)
- Phase 4a 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md), [계획](docs/superpowers/plans/2026-12-24-phase4a-reconciliation.md)
- Phase 4b 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-25-phase4b-payout-deposit-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4b-payout-deposit.md)
- Phase 4c 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-25-phase4c-settlement-close-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4c-settlement-close.md)
- Phase 4d 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-25-phase4d-schedule-async-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4d-schedule-async.md)
- Phase 5a 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-26-phase5a-ownership-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5a-ownership.md)
- Phase 5b 설계·구현 계획: [설계](docs/superpowers/specs/2026-12-26-phase5b-metrics-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5b-metrics.md)
- Phase 5c 설계·구현 계획·측정 결과: [설계](docs/superpowers/specs/2026-12-26-phase5c-batch-100k-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5c-batch-100k.md), [측정 결과](docs/performance/phase5c-settlement-batch.md)
- Phase 5d 설계·구현 계획·측정 결과: [설계](docs/superpowers/specs/2026-12-27-phase5d-load-recovery-design.md), [계획](docs/superpowers/plans/2026-12-27-phase5d-load-recovery.md), [측정 결과](docs/performance/phase5d-payment-load-recovery.md)

실행과 운영 절차는 [docs/operations.md](docs/operations.md)에 있다.

"""검산(설계 6.1). 앱을 거치지 않고 SQL로 앱의 원장과 두 Mock의 기록을 맞춘다. 카드 단독 결제만 전제한다."""
import environment

# 두 Mock의 승인 기록을 결제사 이름과 함께 모은다
_APPROVED = """(SELECT 'A' AS provider, request_id, ext_tx_id, amount FROM mockpg.mock_authorization
            WHERE status = 'APPROVED'
            UNION ALL SELECT 'B', request_id, ext_tx_id, amount FROM mockpg_b.mock_authorization
            WHERE status = 'APPROVED') m"""
# 승인 원장. 시도가 없는 원장(attempt_id NULL)은 요청 ID가 NULL이라 '원장에만 있음'으로 잡힌다
_LEDGER = """(SELECT e.id, e.amount, e.source_ref, a.provider, a.merchant_request_id, a.ext_tx_id
            FROM payment_entry e LEFT JOIN payment_attempt a ON a.id = e.attempt_id
            WHERE e.action = 'AUTHORIZE') l"""
_SAME = 'm.provider = l.provider COLLATE utf8mb4_0900_bin AND m.request_id = l.merchant_request_id'
# 대조한 건수. 둘 다 0이면 아무것도 확인하지 못한 것이다
LEDGER_COUNT = "SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'"
APPROVED_COUNT = f'SELECT COUNT(*) FROM {_APPROVED}'

# 이름: 어긋난 행의 ID를 돌려주는 조회. 모두 0건이어야 통과다
CHECKS = {
    '원장에만 있음(payment_entry id)':
        f'SELECT l.id FROM {_LEDGER} LEFT JOIN {_APPROVED} ON {_SAME} WHERE m.request_id IS NULL',
    # 힌트가 없으면 승인마다 원장 전체를 훑는다. 7만 건에서 8분이 넘게 걸리던 것이 0.4초가 된다
    'Mock에만 있음(결제사:요청 ID)':
        f"SELECT /*+ NO_MERGE(l) */ CONCAT(m.provider, ':', m.request_id) FROM {_APPROVED} LEFT JOIN {_LEDGER} ON {_SAME} "
        'WHERE l.id IS NULL',
    '금액이나 거래 ID가 다름(payment_entry id)':
        f'SELECT l.id FROM {_LEDGER} JOIN {_APPROVED} ON {_SAME} WHERE l.amount <> m.amount '
        "OR NOT (l.ext_tx_id <=> m.ext_tx_id) OR l.source_ref <> CONCAT(m.provider, ':', m.ext_tx_id)",
    'PAID인데 승인 원장이 하나가 아님(payment id)':
        "SELECT p.id FROM payment p LEFT JOIN payment_leg g ON g.payment_id = p.id "
        "LEFT JOIN payment_entry e ON e.leg_id = g.id AND e.action = 'AUTHORIZE' "
        "WHERE p.status = 'PAID' GROUP BY p.id HAVING COUNT(e.id) <> 1",
    '승인 원장의 결제가 PAID가 아님(payment id)':
        'SELECT p.id FROM payment_entry e JOIN payment_leg g ON g.id = e.leg_id '
        "JOIN payment p ON p.id = g.payment_id WHERE e.action = 'AUTHORIZE' AND p.status <> 'PAID'",
    # 두 결제의 원장이 서로의 시도를 가리키면 위의 대조는 통과한다
    '원장과 시도의 leg가 다름(payment_entry id)':
        'SELECT e.id FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id '
        "WHERE e.action = 'AUTHORIZE' AND e.leg_id <> a.leg_id",
    '결제사 승인이 둘 이상(payment id)':
        f'SELECT g.payment_id FROM {_APPROVED} JOIN payment_attempt a '
        'ON m.provider = a.provider COLLATE utf8mb4_0900_bin '
        'AND a.merchant_request_id = m.request_id JOIN payment_leg g ON g.id = a.leg_id '
        'GROUP BY g.payment_id HAVING COUNT(*) > 1',
    '남은 미확정 시도': "SELECT id FROM payment_attempt WHERE status IN ('SENDING', 'UNKNOWN')",
}


def run():
    failures = {}
    for name, query in CHECKS.items():
        rows = environment.sql(query)
        if rows:
            failures[name] = [row[0] for row in rows]
    counts = {'ledger': int(environment.sql(LEDGER_COUNT)[0][0]),
              'approved': int(environment.sql(APPROVED_COUNT)[0][0])}
    if not any(counts.values()):
        failures['대조한 원장과 Mock 승인이 모두 0건'] = []
    parked = environment.sql("SELECT COUNT(*) FROM recovery_task WHERE state = 'PARKED'")
    return {'passed': not failures, 'failures': failures, 'counts': counts, 'parked': int(parked[0][0]) if parked else 0}


def report(result):
    for name, ids in result['failures'].items():
        print(f'검산 실패: {name} {len(ids)}건: {", ".join(ids[:20])}{" ..." if len(ids) > 20 else ""}')
    print(f'검산 {"통과" if result["passed"] else "실패"} (원장 {result["counts"]["ledger"]}건, Mock 승인 {result["counts"]["approved"]}건, '
          f'격리된 작업 {result["parked"]}건)')

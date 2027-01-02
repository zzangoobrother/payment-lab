"""부분 취소 도중의 강제 종료 실험(Phase 6b 설계 6.2). 한 번 실행이 한 회차다.

품목 3개 주문을 결제한 뒤 품목을 하나씩 취소하는 도중에 앱을 SIGKILL하고 다시 띄운다. 복구가 끝나면 앱을 거치지 않고
SQL로 앱의 원장·취소 건·포인트와 두 Mock의 취소 기록을 맞춘다.
"""
import collections
import concurrent.futures
import contextlib
import heapq
import http.client
import json
import os
import pathlib
import random
import shutil
import signal
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

import environment
import faults

ORDERS = 300
MEMBERS = 30
ITEMS = ('A', 'B', 'C')
THREADS = 10
RETRY_SECONDS = 0.5
# 죽이고 다시 띄우기까지
DOWN_SECONDS = 5
# 재시작 뒤의 기한. 결제사의 승인 기한(5분)에 복구의 조회 간격을 더한 값보다 넉넉하다
DEADLINE_SECONDS = 720
# 앱의 결제사 응답 제한(2초)보다 길어 앱이 결과를 모르게 된다. 주문 n이 DELAY_EVERY의 배수인 결제에 건다
DELAY_EVERY = 3
DELAY_MILLIS = 3000
# 회원마다 만료가 다른 적립분 2개를 이 금액씩 적립한다. 주문 10건의 포인트가 첫 적립분을 넘는다
LOT_POINTS = 30_000
LOT_DAYS = (30, 60)
FAULT_ENV = 'BENCH_MOCK_FAULTS'

# 이름: 설명. 값이 0이어야 통과한다
CRITERIA = {
    'items_without_one_completed': '품목마다 COMPLETED 취소 1건이 아님',
    'payments_not_canceled': '모든 결제가 CANCELED가 아님',
    'other_status_cancels': 'COMPLETED·NOT_PROCESSED·REJECTED가 아닌 취소 건',
    'rejected_cancels': 'REJECTED 취소 건(거절은 주입하지 않았다)',
    'not_processed_with_effects': 'NOT_PROCESSED 취소에 원장·복원·결제사 취소가 있음',
    'over_canceled': '초과 취소',
    'cancel_sum_mismatch': '결제사 취소 합 = 앱 취소 원장 합 = 승인 금액이 아님',
    'leg_canceled_amount_mismatch': 'Leg의 누적 취소액이 승인 금액·취소 원장 합과 다름',
    'cancel_record_mismatch': '취소 건의 몫이 취소 원장·취소 품목의 합과 다름',
    'provider_record_mismatch': '완료한 취소와 결제사의 취소 기록이 일대일이 아님',
    'completed_without_one_restore': '포인트 복원이 COMPLETED 취소마다 1건이 아님',
    'member_balance_changed': '회원의 포인트 잔액이 결제 전과 다름',
    'parked_tasks': '격리된 작업',
    'unsettled': '미확정 시도와 대기 중인 작업',
    'unfinished_items': '기한 안에 취소를 끝내지 못한 품목',
    'unexpected_responses': '다시 보낼 수 없는 응답',
    'missing_delays': '예약한 지연 수가 기대와 다름',
    'completed_without_one_item': 'COMPLETED 취소의 품목이 정확히 1개가 아님',
    'cancel_item_wrong_payment': '취소 품목의 확정본이 다른 결제의 것',
    'cancel_entry_wrong_payment': '취소 원장의 Leg가 다른 결제의 것',
    'cancel_attempt_wrong_payment': '취소 시도의 Leg가 다른 결제의 것',
    'cancel_entry_wrong_attempt': '취소 원장이 취소 건이나 그 결제사 시도에 이어지지 않음',
    'restore_wrong_member': 'RESTORE 원장의 회원이 취소한 결제의 회원이 아님',
    'restore_lot_wrong_payment': '복원한 적립분의 예약이 다른 결제의 것',
}
# 대조한 수. 품목을 하나씩 취소하므로 주문 수 × 품목 수(expected_cancels)와 정확히 같아야 한다
COMPARED = {
    'compared_cancels': '대조한 COMPLETED 취소',
    'compared_provider_cancels': '대조한 결제사 취소',
}
# 0이면 시험하지 못한 것이다
REQUIRED = {'unknown_delayed_cancels': '지연이 걸려 앱이 결과를 몰랐던 취소'}


def next_action(status, code):
    """취소 응답 다음에 할 일. (None, None)은 답을 받지 못한 것이다."""
    if status == 200:
        return 'done'
    if status in (None, 202, 503) or (status, code) == (409, 'CANCEL_IN_PROGRESS'):
        return 'same-key'
    # 거절되거나 미처리로 닫힌 키는 계속 422이므로 새 키로 보낸다
    if (status, code) == (422, 'CANCEL_REJECTED'):
        return 'new-key'
    return 'fail'


def verdict(counts):
    """검산과 클라이언트의 수로 판정한다. failed에 어긋난 조건의 이름이 남는다. 없는 값은 확인하지 못한 것이다."""
    failed = []
    returncode = counts.get('app_returncode')
    if returncode != -signal.SIGKILL:
        # 스스로 죽었거나 강제 종료까지 가지 못했다
        failed.append(f'도구가 앱을 SIGKILL로 죽이지 못해 무효입니다(returncode {returncode})')
    elif not counts.get('in_progress_at_kill'):
        failed.append('죽인 순간 진행 중이던 취소가 없어 무효입니다')
    valid = not failed
    for key, label in CRITERIA.items():
        value = counts.get(key)
        if value is None:
            failed.append(f'{label}: 확인하지 못함')
        elif value:
            failed.append(f'{label}: {value}')
    expected = counts.get('expected_cancels')
    failed += [f'{label}: {counts.get(key)}건(기대 {expected})' for key, label in COMPARED.items()
               if expected is None or counts.get(key) != expected]
    failed += [f'{label}: 0건' for key, label in REQUIRED.items() if not counts.get(key)]
    return {'valid': valid, 'passed': not failed, 'failed': failed}


# ---- 검산 SQL ----

_MOCKS = (('A', 'mockpg'), ('B', 'mockpg_b'))
_BIN = 'COLLATE utf8mb4_0900_bin'


def _union(select, where):
    return '(' + ' UNION ALL '.join(
        f"SELECT '{name}' AS provider, {select} FROM {db}.{where}" for name, db in _MOCKS) + ')'


_PROVIDER_CANCELS = _union('cancel_request_id, original_ext_tx_id, amount', "mock_cancellation WHERE status = 'CANCELED'")
_PROVIDER_APPROVALS = _union('ext_tx_id, amount', "mock_authorization WHERE status = 'APPROVED'")
_CANCELED_BY_ORIGINAL = (f'(SELECT provider, original_ext_tx_id, SUM(amount) AS total FROM {_PROVIDER_CANCELS} p '
                         'GROUP BY provider, original_ext_tx_id)')
# 앱 원장의 Leg별 합
_LEGS = ("(SELECT leg_id, SUM(IF(action = 'AUTHORIZE', amount, 0)) AS approved, "
         "SUM(IF(action = 'CANCEL', amount, 0)) AS canceled FROM payment_entry GROUP BY leg_id)")


def _share(method):
    """취소 건의 한 수단 몫이 그 취소 건의 취소 원장 합, 취소 품목의 합과 다르다."""
    column = f'{method.lower()}_amount'
    return (f'c.{column} <> (SELECT COALESCE(SUM(e.amount), 0) FROM payment_entry e '
            "JOIN payment_leg g ON g.id = e.leg_id WHERE e.cancel_id = c.id AND e.action = 'CANCEL' "
            f"AND g.method = '{method}') OR c.{column} <> (SELECT COALESCE(SUM(l.{column}), 0) "
            'FROM payment_cancel_item i JOIN payment_quote_line l ON l.id = i.quote_line_id WHERE i.cancel_id = c.id)')


# 취소 건의 결제사 취소 기록. 요청 ID, 원거래, 결제사가 모두 맞아야 같은 취소다
_MATCHED = (f'FROM payment_attempt a JOIN {_PROVIDER_CANCELS} p ON p.provider = a.provider {_BIN} '
            'AND p.cancel_request_id = a.merchant_request_id WHERE a.id = c.attempt_id')
_ORIGINAL = ('EXISTS (SELECT 1 FROM payment_attempt o JOIN payment_entry e ON e.attempt_id = o.id '
             "WHERE e.action = 'AUTHORIZE' AND o.leg_id = a.leg_id AND o.ext_tx_id = p.original_ext_tx_id "
             'AND o.provider = a.provider)')
_RESTORES = ("FROM point_ledger g WHERE g.ref_type = 'PAYMENT_CANCEL' AND g.action = 'RESTORE' "
             'AND g.ref_id = CONCAT(c.id)')


def checks(orders, members, sending_at_kill=()):
    """이름: 수 하나를 돌려주는 조회. CRITERIA의 것은 어긋난 수, COMPARED와 REQUIRED의 것은 센 수다."""
    items = orders * len(ITEMS)
    # 죽을 때 SENDING이던 시도는 재시작 뒤 첫 조회가 실패하면 UNKNOWN을 거친다. 지연 때문이 아니므로 증거에서 뺀다
    cut = f' AND a.id NOT IN ({",".join(map(str, sending_at_kill))})' if sending_at_kill else ''
    balance = LOT_POINTS * len(LOT_DAYS)

    def count(source):
        return f'SELECT COUNT(*) FROM {source}'

    completed = "payment_cancel c WHERE c.status = 'COMPLETED'"
    return {
        'items_without_one_completed':
            f'SELECT ABS(COUNT(*) - {items}) + COALESCE(SUM(done <> 1), 0) FROM (SELECT COUNT(c.id) AS done '
            'FROM payment_quote_line l LEFT JOIN payment_cancel_item i ON i.quote_line_id = l.id '
            "LEFT JOIN payment_cancel c ON c.id = i.cancel_id AND c.status = 'COMPLETED' GROUP BY l.id) t",
        'payments_not_canceled':
            f"SELECT ABS(COUNT(*) - {orders}) + COALESCE(SUM(status <> 'CANCELED'), 0) FROM payment",
        'other_status_cancels':
            count("payment_cancel WHERE status NOT IN ('COMPLETED', 'NOT_PROCESSED', 'REJECTED')"),
        'rejected_cancels': count("payment_cancel WHERE status = 'REJECTED'"),
        'not_processed_with_effects':
            count("payment_cancel c WHERE c.status = 'NOT_PROCESSED' AND ("
                  'EXISTS (SELECT 1 FROM payment_entry e WHERE e.cancel_id = c.id) '
                  'OR EXISTS (SELECT 1 FROM point_restore_lot r WHERE r.cancel_id = c.id) '
                  f'OR EXISTS (SELECT 1 {_RESTORES}) OR EXISTS (SELECT 1 {_MATCHED}))'),
        'over_canceled':
            f'SELECT (SELECT COUNT(*) FROM {_LEGS} t WHERE t.canceled > t.approved) + (SELECT COUNT(*) '
            f'FROM {_PROVIDER_APPROVALS} m JOIN {_CANCELED_BY_ORIGINAL} s ON s.provider = m.provider '
            'AND s.original_ext_tx_id = m.ext_tx_id WHERE s.total > m.amount)',
        # 카드 Leg는 결제사 승인·취소 합까지, 포인트 Leg는 앱의 원장만 맞춘다
        'cancel_sum_mismatch':
            f'SELECT (SELECT COUNT(*) FROM {_LEGS} t WHERE t.canceled <> t.approved) + (SELECT COUNT(*) '
            'FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id '
            f'LEFT JOIN {_PROVIDER_APPROVALS} m ON m.provider = a.provider {_BIN} AND m.ext_tx_id = a.ext_tx_id '
            f'LEFT JOIN {_CANCELED_BY_ORIGINAL} s ON s.provider = a.provider {_BIN} '
            "AND s.original_ext_tx_id = a.ext_tx_id WHERE e.action = 'AUTHORIZE' "
            'AND NOT (m.amount <=> e.amount AND s.total <=> e.amount))',
        'leg_canceled_amount_mismatch':
            count(f'payment_leg g LEFT JOIN {_LEGS} t ON t.leg_id = g.id WHERE g.canceled_amount <> g.amount '
                  "OR NOT (g.canceled_amount <=> t.canceled) OR g.status <> 'CANCELED'"),
        'cancel_record_mismatch':
            count(f"{completed} AND ({_share('CARD')} OR {_share('POINT')} OR EXISTS (SELECT 1 "
                  'FROM payment_cancel_item i WHERE i.cancel_id = c.id AND i.completed_line_id IS NULL))'),
        'provider_record_mismatch':
            f'SELECT (SELECT COUNT(*) FROM {completed} AND c.card_amount > 0 AND NOT EXISTS '
            f'(SELECT 1 {_MATCHED} AND p.amount = c.card_amount AND {_ORIGINAL})) + (SELECT COUNT(*) '
            f'FROM {_PROVIDER_CANCELS} p WHERE NOT EXISTS (SELECT 1 FROM payment_attempt a JOIN payment_cancel c '
            "ON c.attempt_id = a.id WHERE c.status = 'COMPLETED' "
            f'AND a.provider {_BIN} = p.provider AND a.merchant_request_id = p.cancel_request_id))',
        'completed_without_one_restore':
            f'SELECT (SELECT COUNT(*) FROM {completed} AND c.point_amount > 0 AND ('
            f'(SELECT COUNT(*) {_RESTORES}) <> 1 OR (SELECT COALESCE(SUM(g.delta), 0) {_RESTORES}) <> c.point_amount '
            'OR (SELECT COALESCE(SUM(r.amount), 0) FROM point_restore_lot r WHERE r.cancel_id = c.id) '
            "<> c.point_amount)) + (SELECT COUNT(*) FROM point_ledger g WHERE g.action = 'RESTORE' AND NOT EXISTS "
            f'(SELECT 1 FROM {completed} AND g.ref_id = CONCAT(c.id)))',
        'member_balance_changed':
            f'SELECT ABS(COUNT(*) - {members}) + COALESCE(SUM(a.balance <> {balance} OR a.reserved <> 0 '
            'OR a.balance <> (SELECT COALESCE(SUM(l.remaining), 0) FROM point_lot l WHERE l.member_id = a.member_id) '
            'OR a.balance <> (SELECT COALESCE(SUM(g.delta), 0) FROM point_ledger g WHERE g.member_id = a.member_id)), 0) '
            'FROM point_account a',
        'completed_without_one_item':
            count(f'{completed} AND (SELECT COUNT(*) FROM payment_cancel_item i WHERE i.cancel_id = c.id) <> 1'),
        # 아래는 소속 검사다. 취소 건별 합계만 보면 금액이 같은 두 취소의 참조가 서로 바뀌어도 맞는 것으로 나온다
        'cancel_item_wrong_payment':
            count('payment_cancel_item i JOIN payment_cancel c ON c.id = i.cancel_id '
                  'JOIN payment_quote_line l ON l.id = i.quote_line_id JOIN payment_quote q ON q.id = l.quote_id '
                  'WHERE q.payment_id <> c.payment_id'),
        'cancel_entry_wrong_payment':
            count('payment_entry e JOIN payment_cancel c ON c.id = e.cancel_id JOIN payment_leg g ON g.id = e.leg_id '
                  'WHERE g.payment_id <> c.payment_id'),
        'cancel_attempt_wrong_payment':
            count('payment_cancel c JOIN payment_attempt a ON a.id = c.attempt_id '
                  'JOIN payment_leg g ON g.id = a.leg_id WHERE g.payment_id <> c.payment_id'),
        # 정산은 카드 취소 원장을 시도와 내부 조인해 읽으므로 연결이 없거나 틀리면 환불을 놓친다.
        # 이 실험에는 보상 취소가 없어 취소 건이 없는 취소 원장도 없어야 한다
        'cancel_entry_wrong_attempt':
            count('payment_entry e JOIN payment_leg g ON g.id = e.leg_id '
                  "LEFT JOIN payment_cancel c ON c.id = e.cancel_id WHERE e.action = 'CANCEL' AND (e.cancel_id IS NULL "
                  "OR (g.method = 'CARD' AND (e.attempt_id IS NULL OR c.attempt_id IS NULL "
                  "OR e.attempt_id <> c.attempt_id)) OR (g.method = 'POINT' AND e.attempt_id IS NOT NULL))"),
        'restore_wrong_member':
            count("point_ledger g JOIN payment_cancel c ON g.ref_id = CONCAT(c.id) "
                  'JOIN payment p ON p.id = c.payment_id '
                  "WHERE g.ref_type = 'PAYMENT_CANCEL' AND g.action = 'RESTORE' AND g.member_id <> p.member_id"),
        'restore_lot_wrong_payment':
            count('point_restore_lot r JOIN payment_cancel c ON c.id = r.cancel_id '
                  'JOIN point_reservation_lot rl ON rl.id = r.reservation_lot_id '
                  'JOIN point_reservation v ON v.id = rl.reservation_id JOIN payment_leg g ON g.id = v.leg_id '
                  'WHERE g.payment_id <> c.payment_id'),
        'parked_tasks': count("recovery_task WHERE state = 'PARKED'"),
        'unsettled':
            "SELECT (SELECT COUNT(*) FROM payment_attempt WHERE status IN ('SENDING', 'UNKNOWN')) + "
            "(SELECT COUNT(*) FROM recovery_task WHERE state = 'PENDING')",
        # 지연을 예약한 결제의 첫 취소 시도(지연을 쓰는 시도) 가운데 UNKNOWN을 거쳐 확정된 것. 시도의 version은 상태가 바뀔 때마다 늘어
        # SENDING에서 바로 확정되면 1이고, UNKNOWN을 거치면 2 이상이다
        'unknown_delayed_cancels':
            count('payment_attempt a JOIN payment_leg g ON g.id = a.leg_id JOIN payment p ON p.id = g.payment_id '
                  'JOIN orders o ON o.channel = p.channel AND o.order_ref = p.order_ref '
                  "WHERE a.operation = 'CANCEL' AND a.status = 'SUCCEEDED' AND a.version >= 2 "
                  f'AND (o.id - 1) % {DELAY_EVERY} = 0 AND a.id = (SELECT MIN(b.id) FROM payment_attempt b '
                  "WHERE b.leg_id = a.leg_id AND b.operation = 'CANCEL')" + cut),
        'compared_cancels': count(completed),
        'compared_provider_cancels': count(f'{_PROVIDER_CANCELS} p'),
    }


# 미확정이 남아 있어도 셀 수 있는 것. 나머지 검산은 미확정과 대기 작업이 0이 된 뒤에만 한다
_ALWAYS = ('parked_tasks', 'unsettled', 'unknown_delayed_cancels')


def audit(drained, orders, members, sending_at_kill=()):
    found = checks(orders, members, sending_at_kill)
    settled = drained and environment.scalar(found['unsettled']) == '0'
    return {key: int(environment.scalar(query)) for key, query in found.items() if settled or key in _ALWAYS}


# ---- HTTP ----

def post(path, body, headers):
    """(응답 코드, 본문). 연결이 끊기거나 시간이 넘어 답을 못 받으면 (None, None)이다."""
    request = urllib.request.Request(environment.APP_URL + path, data=json.dumps(body).encode(),
                                     headers={'Content-Type': 'application/json', **headers})
    try:
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.status, json.load(response)
        except urllib.error.HTTPError as error:
            with error:
                raw = error.read()
            try:
                return error.code, json.loads(raw)
            # JSON이 아닌 오류 본문도 답은 답이다. 다시 보내지 않고 실패로 드러낸다
            except ValueError:
                return error.code, {}
    # 본문을 읽다 끊긴 것도 답을 받지 못한 것이다
    except (OSError, ValueError, http.client.HTTPException):
        return None, None


def client_headers(member, key):
    return {'X-Client-Token': 'bench-on', 'X-Member-Id': str(member), 'Idempotency-Key': key}


def send_cancel(task):
    status, body = post(f"/v1/payments/{task['payment_id']}/cancel", {'itemRefs': [task['item']]},
                        client_headers(task['member'], task['key']))
    return status, None if status in (None, 200, 202) else body.get('code')


class Client:
    """품목 취소를 threads개가 동시에 보낸다. 다시 보낼 것은 retry_seconds 뒤의 차례로 되돌려,
    결과를 기다리는 품목이 스레드를 붙잡지 않는다."""

    def __init__(self, tasks, send, threads=THREADS, retry_seconds=RETRY_SECONDS):
        self.send = send
        self.retry_seconds = retry_seconds
        self.fresh = collections.deque(tasks)
        self.retries = []
        self.sequence = 0
        self.remaining = len(self.fresh)
        self.done = 0
        self.new_keys = 0
        self.responses = collections.Counter()
        self.unexpected = []
        self.stopped = False
        self.changed = threading.Condition()
        self.threads = [threading.Thread(target=self._run, daemon=True) for _ in range(threads)]

    def start(self):
        for thread in self.threads:
            thread.start()

    def wait(self, reached, timeout):
        """reached()가 참이거나 남은 품목이 없거나 timeout이 지날 때까지 기다린다. 앞의 둘이면 True다."""
        with self.changed:
            return self.changed.wait_for(lambda: reached() or not self.remaining or self.stopped, max(timeout, 0))

    def stop(self):
        with self.changed:
            self.stopped = True
            self.changed.notify_all()
        for thread in self.threads:
            thread.join(60)

    def _take(self):
        with self.changed:
            while not self.stopped and self.remaining:
                now = time.monotonic()
                if self.retries and self.retries[0][0] <= now:
                    return heapq.heappop(self.retries)[2]
                if self.fresh:
                    return self.fresh.popleft()
                self.changed.wait(self.retries[0][0] - now if self.retries else self.retry_seconds)
        return None

    def _run(self):
        try:
            while (task := self._take()) is not None:
                status, code = self.send(task)
                self._answered(task, status, code)
        except BaseException as error:
            # 도구의 오류를 성공으로 넘기지 않는다
            with self.changed:
                self.unexpected.append(f'도구 오류: {error!r}')
                self.stopped = True
                self.changed.notify_all()

    def _answered(self, task, status, code):
        action = next_action(status, code)
        with self.changed:
            self.responses[f'{status} {code}'] += 1
            if action == 'done':
                self.done += 1
                self.remaining -= 1
            elif action == 'fail':
                self.unexpected.append(f"결제 {task.get('payment_id')} 품목 {task['item']}: {status} {code}")
                self.remaining -= 1
            else:
                if action == 'new-key':
                    task['key'] = str(uuid.uuid4())
                    self.new_keys += 1
                self.sequence += 1
                heapq.heappush(self.retries, (time.monotonic() + self.retry_seconds, self.sequence, task))
            self.changed.notify_all()


# ---- 입력 ----

def order(n):
    """주문 n의 (품목 (이름, 정가, 상품 할인), 쿠폰, 주문 금액, 포인트). 비례 배분이 나누어떨어지지 않는 값이 섞인다."""
    items = [(ref, 10_000 + (n * 137 + i * 2_003) % 9_000, (n * 13 + i * 7) % 500) for i, ref in enumerate(ITEMS)]
    coupon = 1_000 + (n % 7) * 111
    amount = sum(price - discount for _, price, discount in items) - coupon
    return items, coupon, amount, 3_000 + (n * 101) % 2_000


def member_of(n):
    return n % MEMBERS + 1


def earn_points():
    for member in range(1, MEMBERS + 1):
        for lot, days in enumerate(LOT_DAYS):
            expires = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(time.time() + days * 86_400))
            status, _ = post('/v1/ops/points/earn', {'memberId': member, 'amount': LOT_POINTS, 'expiresAt': expires,
                                                     'earnRef': f'cancel-kill-{member}-{lot}'},
                             {'X-Ops-Token': 'bench', 'X-Operator-Id': 'bench'})
            if status != 201:
                raise SystemExit(f'포인트를 적립하지 못했습니다: {status}')


def seed_orders():
    orders, items = [], []
    for n in range(ORDERS):
        lines, coupon, amount, _ = order(n)
        orders.append(f"({n + 1}, 'C-{n}', 'ONLINE', {member_of(n)}, {amount}, {coupon}, UTC_TIMESTAMP(6))")
        items += [f"({n + 1}, '{ref}', {price}, {discount})" for ref, price, discount in lines]
    environment.sql('INSERT INTO orders (id, order_ref, channel, member_id, amount, coupon_discount, created_at) '
                    f'VALUES {",".join(orders)};'
                    'INSERT INTO order_item (order_id, item_ref, list_amount, product_discount) '
                    f'VALUES {",".join(items)};')


def pay(n):
    _, _, amount, point = order(n)
    status, body = post('/v1/payments', {
        'orderRef': f'C-{n}', 'channel': 'ONLINE', 'authToken': 'mock-ok',
        'legs': [{'method': 'CARD', 'amount': amount - point}, {'method': 'POINT', 'amount': point}]},
        client_headers(member_of(n), str(uuid.uuid4())))
    if status != 201 or body['status'] != 'PAID':
        raise SystemExit(f'결제 {n}이 PAID가 아닙니다: {status} {body and body.get("status", body.get("code"))}')
    return body['paymentId']


def arm_delays():
    """n이 DELAY_EVERY의 배수인 결제의 승인 거래에 저장 뒤 응답 지연을 예약한다. 예약은 그 거래의 첫 취소가 쓴다."""
    rows = environment.sql(
        'SELECT a.provider, a.ext_tx_id FROM orders o JOIN payment_leg g ON g.payment_id = o.active_payment_id '
        "JOIN payment_entry e ON e.leg_id = g.id AND e.action = 'AUTHORIZE' "
        "JOIN payment_attempt a ON a.id = e.attempt_id WHERE g.method = 'CARD' "
        f'AND (o.id - 1) % {DELAY_EVERY} = 0')
    for provider, ext_tx_id in rows:
        request = urllib.request.Request(
            environment.MOCK_URL[provider] + '/admin/cancellation-faults', headers={'Content-Type': 'application/json'},
            data=json.dumps({'originalExtTxId': ext_tx_id, 'action': 'DELAY_AFTER_SAVE',
                             'delayMillis': DELAY_MILLIS}).encode())
        urllib.request.urlopen(request, timeout=10).close()
    return len(rows)


# ---- 장애 주입 ----

def _recreate_mocks(enabled):
    """장애 주입 설정을 바꿔 두 Mock 컨테이너를 새로 만든다. 남은 예약은 프로세스와 함께 사라진다."""
    previous = os.environ.get(FAULT_ENV)
    os.environ[FAULT_ENV] = 'true' if enabled else 'false'
    try:
        environment.compose('up', '-d', '--force-recreate', '--no-deps', 'mock-a', 'mock-b')
    finally:
        if previous is None:
            del os.environ[FAULT_ENV]
        else:
            os.environ[FAULT_ENV] = previous
    environment.wait_mocks()
    environment.require_faults(enabled)


@contextlib.contextmanager
def mock_faults():
    """취소 장애 주입을 켜고, 성공하든 실패하든 끊기든 기본값(꺼짐)으로 되돌린다."""
    try:
        _recreate_mocks(True)
        yield
    finally:
        # 되돌리는 동안의 두 번째 신호가 켜진 채로 남기지 않게 한다
        handlers = {number: signal.signal(number, signal.SIG_IGN)
                    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
        try:
            _recreate_mocks(False)
        finally:
            for number, handler in handlers.items():
                signal.signal(number, handler)


# ---- 실험 ----

def experiment(app, seed=None, before_kill=None, while_down=None):
    """앱이 뜬 상태에서 결제, 취소, 강제 종료, 재시작, 검산까지 한다.

    seed는 주문을 만드는 방법(기본은 SQL), before_kill은 SIGKILL 직전, while_down은 프로세스가 끝나고
    기다린 뒤 다시 띄우기 전에 부른다."""
    earn_points()
    (seed or seed_orders)()
    with concurrent.futures.ThreadPoolExecutor(THREADS) as pool:
        payments = list(pool.map(pay, range(ORDERS)))
    armed = arm_delays()

    tasks = [{'payment_id': payment, 'member': member_of(n), 'item': item, 'key': str(uuid.uuid4())}
             for n, payment in enumerate(payments) for item in ITEMS]
    # 지연이 걸린 첫 취소가 앞부분에 몰리지 않게 섞는다. 순서는 회차마다 같다
    random.Random(0).shuffle(tasks)
    total = len(tasks)
    client = Client(tasks, send_cancel)
    killed_at = ready = in_progress = completed_at_kill = returncode = None
    alive_before_kill = None
    interrupted = []
    sending_at_kill = []

    def app_died():
        return app.process.poll() is not None

    try:
        client.start()
        client.wait(lambda: client.done > total // 3 or app_died(), DEADLINE_SECONDS)
        with client.changed:
            done, remaining = client.done, client.remaining
        if app_died():
            returncode, alive_before_kill = app.process.returncode, False
        elif done > total // 3 and remaining:
            alive_before_kill = True
            # 죽이기 직전의 완료 수다
            with client.changed:
                completed_at_kill = client.done
            if before_kill:
                before_kill()
            app.kill()
            killed_at = time.time()
            returncode = app.process.returncode
            interrupted = [int(row[0]) for row in environment.sql(
                "SELECT id FROM payment_cancel WHERE status = 'IN_PROGRESS' ORDER BY id")]
            in_progress = len(interrupted)
            sending_at_kill = [int(row[0]) for row in environment.sql(
                "SELECT id FROM payment_attempt WHERE operation = 'CANCEL' AND status = 'SENDING' ORDER BY id")]
            print(f'강제 종료: 완료 {completed_at_kill}/{total}, 진행 중인 취소 {in_progress}건', flush=True)
            time.sleep(max(0, killed_at + DOWN_SECONDS - time.time()))
            if while_down:
                while_down()
            ready = app.start()
            client.wait(lambda: False, ready + DEADLINE_SECONDS - time.time())
    finally:
        client.stop()

    deadline = (ready or time.time()) + DEADLINE_SECONDS
    # 스스로 죽은 앱은 남은 작업을 처리하지 않으므로 오래 기다리지 않는다
    drained = faults.drain(10 if alive_before_kill is False else max(deadline - time.time(), 10))
    counts = audit(drained, ORDERS, MEMBERS, sending_at_kill)
    expected_delays = len(range(0, ORDERS, DELAY_EVERY))
    counts.update(
        expected_cancels=total,
        in_progress_at_kill=in_progress,
        app_returncode=returncode,
        unfinished_items=total - client.done,
        unexpected_responses=len(client.unexpected),
        missing_delays=abs(expected_delays - armed),
    )
    statuses = dict(environment.sql('SELECT status, COUNT(*) FROM payment_cancel GROUP BY status'))
    last = environment.scalar('SELECT UNIX_TIMESTAMP(MAX(completed_at)) FROM payment_cancel')
    interrupted_statuses, recovered_after = recovery_of(interrupted, ready)
    # 못 끝낸 품목이 있으면 전체 완료 시간은 없다
    all_done = int(statuses.get('COMPLETED', 0)) == total and not int(statuses.get('IN_PROGRESS', 0))
    return {
        'verdict': {**verdict(counts), 'counts': counts}, 'drained': drained,
        'orders': ORDERS, 'members': MEMBERS, 'items': total,
        'expected_delays': expected_delays, 'armed_delays': armed,
        'unknown_delayed_cancels': counts.get('unknown_delayed_cancels'),
        'killed_at': killed_at, 'restarted_at': ready, 'app_alive_before_kill': alive_before_kill,
        'app_returncode': returncode, 'completed_at_kill': completed_at_kill, 'in_progress_at_kill': in_progress,
        'not_processed': int(statuses.get('NOT_PROCESSED', 0)), 'cancel_statuses': statuses,
        'new_key_resubmissions': client.new_keys,
        # 죽는 순간 진행 중이던 취소만의 복구 시간과, 재시작 뒤 새로 시작한 취소까지 섞인 전체 완료 시간. 기준은 없다
        'interrupted_statuses': interrupted_statuses, 'seconds_to_recover_interrupted': recovered_after,
        'seconds_to_all_done': round(float(last) - ready, 3) if all_done and ready is not None else None,
        'sending_at_kill': sending_at_kill,
        'responses': dict(sorted(client.responses.items())), 'unexpected': client.unexpected[:20],
    }


def recovery_of(ids, ready):
    """죽는 순간 진행 중이던 취소 건의 (최종 상태별 건수, 재시작부터 그 마지막 확정까지의 초).
    하나라도 확정되지 않았으면 시간은 None이다."""
    if not ids:
        return {}, None
    rows = environment.sql('SELECT status, COUNT(*), MAX(UNIX_TIMESTAMP(completed_at)) FROM payment_cancel '
                           f'WHERE id IN ({",".join(map(str, ids))}) GROUP BY status')
    statuses = {status: int(number) for status, number, _ in rows}
    if ready is None or 'IN_PROGRESS' in statuses:
        return statuses, None
    return statuses, round(max(float(at) for _, _, at in rows) - ready, 3)


def save(result, result_file):
    result_file.parent.mkdir(parents=True, exist_ok=True)
    result_file.write_text(json.dumps(result, ensure_ascii=False, indent=2))


def run(args):
    if not pathlib.Path(args.jar).is_file():
        raise SystemExit(f'jar가 없습니다: {args.jar}')
    environment.require_free_ports((environment.APP_PORT, environment.MANAGEMENT_PORT))
    environment.require_free_disk()
    environment.require_mocks(faults_off=False)
    skew = environment.clock_skew()
    environment.require_clock_skew(skew)

    result_file = environment.WORK / 'results' / f'{args.label}.json'
    # 지난 측정의 것을 이번 것으로 읽지 않게 지운다
    result_file.unlink(missing_ok=True)
    app_log = environment.WORK / f'{args.label}.app.log'
    app_log.unlink(missing_ok=True)
    environment.WORK.mkdir(parents=True, exist_ok=True)
    if shutil.which('caffeinate'):
        subprocess.Popen(['caffeinate', '-i', '-w', str(os.getpid())])

    started = time.time()
    result = None
    try:
        with mock_faults():
            environment.reset_databases()
            with environment.App(args.jar, app_log, environment.MOCK_URL['A']) as app:
                app.start()
                described = environment.describe(args.jar)
                measured = experiment(app)
            end_skew = environment.clock_skew()
            if abs(end_skew) > environment.MAX_SKEW_SECONDS:
                measured['verdict'].update(valid=False, passed=False)
                measured['verdict']['failed'].append('시계 차이가 1초를 넘었습니다')
            result = {'passed': measured['verdict']['passed'], 'command': args.command, 'args': vars(args),
                      'started_at': started, 'finished_at': time.time(), 'environment': described,
                      'clock_skew_seconds': [skew, end_skew], **measured}
            # 장애 주입을 되돌리다 실패해도 잰 것은 남는다
            save(result, result_file)
    except BaseException as error:
        if result is not None:
            result.update(passed=False, fault_restore_error=str(error))
            save(result, result_file)
            print(f'장애 주입을 되돌리지 못했습니다. `bench.py up`을 실행하세요. 결과: {result_file}', flush=True)
        raise
    summarize(result, result_file)
    return 0 if result['passed'] else 1


def summarize(result, result_file):
    found = result['verdict']
    print(f'합격: {result["passed"]} (유효 {found["valid"]}, 남은 복구 완료 {result["drained"]})')
    for reason in found['failed']:
        print(f'실패: {reason}')
    keys = (
        'completed_at_kill',
        'in_progress_at_kill',
        'app_returncode',
        'not_processed',
        'new_key_resubmissions',
        'interrupted_statuses',
        'seconds_to_recover_interrupted',
        'seconds_to_all_done',
        'armed_delays',
        'unknown_delayed_cancels',
        'cancel_statuses',
        'responses',
    )
    shown = {key: result[key] for key in keys}
    print(json.dumps(shown, ensure_ascii=False))
    print(f'검산: {json.dumps(found["counts"], ensure_ascii=False)}')
    print(f'결과: {result_file}')

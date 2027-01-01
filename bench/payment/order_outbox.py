"""주문 반영 실험(Phase 6c 설계 6.3~6.5). 결제 앱과 주문 서비스를 함께 띄우고 두 DB를 SQL로 맞춘다.

명령 하나가 한 회차다. outbox-kill은 취소 도중의 강제 종료, order-outage는 부하 중의 주문 서비스 중단,
order-cost는 비용, outbox-blocked는 막힌 이벤트가 쌓였을 때의 선점 후보 조회 시간이다.
"""
import argparse
import contextlib
import csv
import json
import os
import pathlib
import shutil
import statistics
import subprocess
import threading
import time
import urllib.error
import urllib.request

import audit
import cancel_kill
import channel
import environment
import faults
import measure

# 프록시가 주문 서비스의 답을 붙드는 시간
PROXY_DELAY_MILLIS = 200
# 직접 전송은 마지막 확정(부하는 마지막 응답) 뒤 이만큼 지나 맞춘다
DIRECT_SETTLE_SECONDS = 60
# 부하가 끝난 뒤 모든 결제가 주문에 반영돼야 하는 시간
REFLECT_SECONDS = 120
# 밀린 이벤트를 세는 간격
BACKLOG_POLL_SECONDS = 0.5
# 직접 전송의 중단 실험: 죽이기 이만큼 전까지 완료된 결제 가운데 이 비율 이상을 주문 서비스가 받았어야 한다
IN_FLIGHT_SECONDS = 2
DELIVERED_RATIO = 0.9
# 설계의 값. 하나라도 다르게 돌린 회차는 합격으로 보지 않는다
DESIGN = {
    'outbox-kill': {'orders': cancel_kill.ORDERS},
    'order-outage': {'rps': 100, 'warm': 30, 'seconds': 120, 'kill_at': 30, 'down': 30},
    'order-cost': {'rps': 100, 'warm': 30, 'seconds': 120},
}


def _count(value):
    number = int(value)
    if number < 0:
        raise argparse.ArgumentTypeError(f'0 이상이어야 합니다: {value}')
    return number


def add_commands(measured, positive):
    def command(name, help_text, modes):
        added = measured(name, help_text)
        added.add_argument('--order-jar', required=True)
        added.add_argument('--mode', choices=modes, required=True)
        for option, value in DESIGN[name].items():
            added.add_argument('--' + option.replace('_', '-'), type=positive, default=value,
                               help=f'설계의 값 {value}. 바꾸면 합격으로 보지 않는다')

    command('outbox-kill', '취소 도중 결제 앱을 SIGKILL한 뒤 주문 반영을 맞춘다', ('direct', 'outbox'))
    command('order-outage', '부하 중에 주문 서비스를 SIGKILL하고 다시 띄운다', ('direct', 'outbox'))
    command('order-cost', '같은 부하로 전과 Outbox의 비용을 잰다', ('before', 'outbox'))
    blocked = measured('outbox-blocked', '막힌 이벤트가 쌓였을 때의 선점 후보 조회 시간')
    blocked.add_argument('--counts', type=_count, nargs='+', default=[0, 1000, 10000], help='막힌 뒤 이벤트 수')
    blocked.add_argument('--repeats', type=positive, default=21)


def non_design(args):
    """설계와 다르게 준 값."""
    return {key: getattr(args, key) for key, value in DESIGN[args.command].items() if getattr(args, key) != value}


def mark_reduced(verdict, args):
    """설계와 다른 조건의 회차는 기준을 모두 채워도 합격이 아니다."""
    changed = non_design(args)
    if not changed:
        return verdict
    shown = ', '.join(f'{key}={value}' for key, value in changed.items())
    return {**verdict, 'passed': False if verdict['passed'] is not None else None, 'non_design': changed,
            'failed': [f'설계와 다른 조건이라 합격으로 보지 않습니다: {shown}', *verdict['failed']]}


# ---- 판정 ----
# DB와 프로세스를 모르는 순수 함수다

# 이름: 설명. 값이 0이어야 통과한다
CRITERIA = {
    'missing_events': '확정 사실 가운데 주문 서비스가 받지 않은 것',
    'excess_events': '확정 사실에 없는 수신 기록',
    'order_status_mismatch': '주문의 상태나 결제 ID가 결제와 다름',
    'canceled_amount_mismatch': '주문의 취소 누적액이 결제의 완료한 취소 합과 다름',
    'item_mismatch': '품목의 취소 표시가 결제의 완료한 취소와 다름',
    'orders_not_canceled': '모든 주문이 CANCELED가 아님',
    'items_not_canceled': '모든 품목이 취소가 아님',
    'amount_not_full': '취소 누적액이 주문 금액이 아님',
    'sequence_mismatch': '주문마다 순번 1~4가 하나씩이 아님',
    'outbox_not_sent_count': 'SENT 이벤트 수가 기대와 다름',
    'inbox_count': '수신 기록 수가 기대와 다름',
    'event_id_mismatch': 'outbox_event와 inbox_event의 ID가 일대일이 아님',
    'outbox_pending': '보내지 못하고 남은 PENDING 이벤트',
    'outbox_parked': '격리된 이벤트',
    'after_deadline': '재시작 뒤의 기한까지 보내지 못한 이벤트',
    'payment_side_failed': '결제 쪽 6b 검산에서 어긋난 조건',
}
# 강제 종료 실험의 두 상태. 하나라도 0이면 죽인 순간이 그 경우를 만들지 못한 것이다
STATES = {'before_send': '전송 전', 'applied_before_mark': '반영 뒤, 완료 표시 전'}


def kill_states(pending_ids, proxy_log, kill_at):
    """다시 띄우기 전에 PENDING이던 이벤트를 프록시의 기록으로 가른다(설계 6.3). kill_at은 SIGKILL 직전의 에포크 초다."""
    received = {line['eventId'] for line in proxy_log}
    answered = set() if kill_at is None else {
        line['eventId'] for line in proxy_log
        if 'answeredAt' in line and 200 <= line['status'] < 300 and line['answeredAt'] < kill_at * 1e6}
    return {'before_send': sum(event not in received for event in pending_ids),
            'applied_before_mark': sum(event in answered for event in pending_ids)}


def outbox_verdict(counts):
    failed = [f'{label} 상태가 0건이라 무효입니다' for key, label in STATES.items() if not counts.get(key)]
    valid = not failed
    for key, label in CRITERIA.items():
        value = counts.get(key)
        if value is None:
            failed.append(f'{label}: 확인하지 못함')
        elif value:
            failed.append(f'{label}: {value}')
    return {'valid': valid, 'passed': not failed, 'failed': failed}


def window_p95(samples, start, end):
    """[start, end]에 든 표본 (시각, 값)의 p95. 표본이 없으면 None이다."""
    if start is None or end is None:
        return None
    return measure.percentile(sorted(value for at, value in samples if start <= at <= end), 0.95)


def delivery_lag(rows):
    """저장부터 수신까지의 p50, p95(ms). rows는 (저장 시각, 수신 시각)이고 단위는 초다."""
    lags = sorted(round((received - created) * 1000, 3) for created, received in rows)
    return {'count': len(lags), 'p50_ms': measure.percentile(lags, 0.5), 'p95_ms': measure.percentile(lags, 0.95)}


def load_verdict(responses, p95, missing=0, outage_p95=None, outage=False):
    """부하 실험의 판정(설계 6.4, 6.5). missing은 기한 안에 주문에 반영되지 않은 것의 수이고 확인하지 않았으면 None이다.
    outage면 지연의 기준(본 구간 전체와 중단 구간)까지 본다. 비용은 전의 jar와 견주므로 회차마다의 기준이 없다."""
    failed = []
    if set(responses) != {'201:PAID'}:
        failed.append(f'본 구간의 응답이 모두 201 PAID가 아닙니다: {responses}')
    if outage:
        for label, value in (('본 구간', p95), ('중단 구간', outage_p95)):
            if value is None or value > measure.TARGET_P95_MS:
                failed.append(f'{label}의 p95가 {measure.TARGET_P95_MS}ms 이하가 아닙니다: {value}')
    if missing != 0:
        failed.append(f'부하가 끝나고 {REFLECT_SECONDS}초 안에 주문에 반영되지 않은 것: {missing}')
    return {'valid': True, 'passed': not failed, 'failed': failed}


def invalidate(verdict, reason):
    """회차를 무효로 하고 까닭을 남긴다. 판정이 없는 회차(passed None)는 그대로 둔다."""
    verdict.update(valid=False, passed=None if verdict['passed'] is None else False)
    verdict['failed'].append(reason)


def jar_problem(mode, outbox_events):
    """방식과 jar가 어긋난 까닭. 없으면 None이다. outbox_events는 회차가 끝난 뒤 outbox_event의 행 수다."""
    if mode == 'direct' and outbox_events:
        return f'direct인데 outbox_event에 {outbox_events}행이 있습니다. jar가 방식과 다릅니다'
    if mode == 'outbox' and not outbox_events:
        return 'outbox인데 outbox_event가 비어 있습니다. jar가 방식과 다르거나 이벤트를 저장하지 않았습니다'
    return None


def kill_delivery_problem(proxy_log, kill_at):
    """강제 종료 회차에서 전송이 있었다는 증거가 없는 까닭. 없으면 None이다. 전송하지 않는 jar를 거른다."""
    if not any('receivedAt' in line for line in proxy_log):
        return '프록시가 받은 요청이 없습니다. 전송하지 않는 jar입니다'
    if kill_at is None or not any('answeredAt' in line and 200 <= line['status'] < 300
                                  and line['answeredAt'] < kill_at * 1e6 for line in proxy_log):
        return '죽이기 전에 주문 서비스가 2xx로 답한 요청이 없습니다'
    return None


def outage_delivery_problem(delivery):
    """직접 전송의 중단 회차에서 죽이기 전의 전송이 확인되지 않는 까닭. 없으면 None이다.
    delivery는 죽이기 조금 전까지 완료된 결제 수(completed)와 그 가운데 주문 서비스가 받은 수(received)다."""
    completed, received = delivery['completed'], delivery['received']
    if not received or received < completed * DELIVERED_RATIO:
        return (f'죽이기 전에 완료된 결제 {completed}건 가운데 주문 서비스가 받은 것이 {received}건뿐입니다. '
                '전송하지 않는 jar이거나 중단 전부터 전송이 실패했습니다')
    return None


def event_problem(mode, counts):
    """반영을 따질 대상이 제대로 생기지 않은 까닭. 없으면 None이다. 대상이 없으면 어긋남도 0이라 합격처럼 보인다.

    counts는 facts(등록 식별자가 있는 완료 결제), paid_payments(완료 결제, 예열 포함), responded(본 구간의 201 PAID),
    outbox_events(outbox_event의 행)다."""
    mismatch = jar_problem(mode, counts['outbox_events'])
    if mismatch:
        return mismatch
    facts = counts['facts']
    if not facts:
        return '이벤트 대상(등록 식별자가 있는 완료 결제)이 0건입니다'
    if facts != counts['paid_payments']:
        return f'이벤트 대상 {facts}건이 완료 결제 {counts["paid_payments"]}건과 다릅니다'
    if facts < counts['responded']:
        return f'이벤트 대상 {facts}건이 본 구간의 201 PAID {counts["responded"]}건보다 적습니다'
    # 부하에는 취소가 없어 결제마다 이벤트가 하나다
    if mode == 'outbox' and counts['outbox_events'] != facts:
        return f'outbox_event {counts["outbox_events"]}행이 이벤트 대상 {facts}건과 다릅니다'
    return None


def judge_load(mode, outage, summary, missing, outage_p95, order_audit, event_counts, backlog, audit_passed, drained,
               delivery=None):
    """부하 실험 한 회차의 판정을 모은다. before는 missing, order_audit, event_counts가 None이다."""
    if mode == 'direct':
        # 직접 전송에는 합격 기준이 없다. 반영되지 않은 수를 적는다
        verdict = {'valid': True, 'passed': None, 'failed': []}
    else:
        verdict = load_verdict(summary['responses'], summary['p95'], missing=0 if mode == 'before' else missing,
                               outage_p95=outage_p95, outage=outage)
        # 비용의 Outbox 회차는 실제로 전송한 것이어야 하고, 두 실험 모두 반영 뒤의 두 DB가 맞아야 한다
        for key, value in (order_audit or {}).items():
            if value:
                verdict['failed'].append(f'{CRITERIA[key]}: {value}')
                verdict['passed'] = False
    reasons = [measure.load_problem(summary) or measure.unfinished_problem(summary)]
    if mode != 'before':
        reasons.append(event_problem(mode, {**event_counts, 'responded': summary['responses'].get('201:PAID', 0)}))
    if outage and mode == 'outbox' and not backlog['at_ready']:
        reasons.append('주문 서비스가 준비됐을 때 밀린 이벤트가 0건이라 중단이 밀림을 만들지 못했습니다')
    if outage and mode == 'direct':
        reasons.append(outage_delivery_problem(delivery))
    # 결제 쪽 검산과 남은 복구는 어느 방식이든 맞아야 한다
    if not audit_passed:
        reasons.append('결제 검산에 실패했습니다')
    elif not drained:
        reasons.append('남은 복구가 끝나지 않았습니다')
    for reason in filter(None, reasons):
        invalidate(verdict, reason)
    return verdict


def paid_samples(lines):
    """k6의 CSV에서 paid_ms 표본 (에포크 초, ms). 시각은 밀리초로 남긴 것이어야 한다."""
    return [(int(row['timestamp']) / 1000, float(row['metric_value']))
            for row in csv.DictReader(lines) if row['metric_name'] == 'paid_ms']


# ---- 검산 SQL ----
# 앱을 거치지 않는다. 두 DB는 같은 MySQL에 있어 한 문장으로 맞춘다

# 결제 완료로 확정된 결제. CANCELING과 CANCELED는 완료를 지난 것이다
_PAID = "p.status IN ('PAID', 'CANCELING', 'CANCELED') AND p.order_registration_id IS NOT NULL"
# 두 DB의 문자 집합이 달라, 파생 표의 열을 주문 서비스의 것에 맞춰야 조인에 인덱스를 쓴다
_REG = 'CONVERT(p.order_registration_id USING utf8mb4) COLLATE utf8mb4_0900_bin'
_PAYMENTS = f'(SELECT {_REG} AS reg, p.id FROM payment_lab.payment p WHERE {_PAID})'
# 확정 사실 (등록 식별자, 순번). 결제 완료가 1이고 완료한 취소가 2부터다
_FACTS = (f'(SELECT {_REG} AS reg, 1 AS sequence FROM payment_lab.payment p WHERE {_PAID} UNION ALL '
          f'SELECT {_REG}, 1 + ROW_NUMBER() OVER (PARTITION BY c.payment_id ORDER BY c.id) '
          'FROM payment_lab.payment_cancel c JOIN payment_lab.payment p ON p.id = c.payment_id '
          "WHERE c.status = 'COMPLETED' AND p.order_registration_id IS NOT NULL)")
_RECEIVED = ('(SELECT o.registration_id AS reg, i.sequence FROM order_lab.inbox_event i '
             'JOIN order_lab.orders o ON o.id = i.order_id)')
_CANCEL_TOTALS = ('(SELECT payment_id, SUM(card_amount + point_amount) AS total FROM payment_lab.payment_cancel '
                  "WHERE status = 'COMPLETED' GROUP BY payment_id)")
_EXPECTED = (f'order_lab.orders o LEFT JOIN {_PAYMENTS} p ON p.reg = o.registration_id '
             f'LEFT JOIN {_CANCEL_TOTALS} c ON c.payment_id = p.id')
_CANCELED_ITEMS = (f'(SELECT DISTINCT p.reg, l.item_ref FROM {_PAYMENTS} p '
                   'JOIN payment_lab.payment_cancel c ON c.payment_id = p.id '
                   'JOIN payment_lab.payment_cancel_item x ON x.cancel_id = c.id '
                   "JOIN payment_lab.payment_quote_line l ON l.id = x.quote_line_id WHERE c.status = 'COMPLETED')")
_EVENT_ID = 'CONVERT(e.event_id USING utf8mb4) COLLATE utf8mb4_0900_bin'


def _unmatched(left, right):
    return (f'SELECT COUNT(*) FROM {left} a LEFT JOIN {right} b ON b.reg = a.reg AND b.sequence = a.sequence '
            'WHERE b.reg IS NULL')


def audit_statements(orders=None, outbox=True):
    """이름: 수 하나를 돌려주는 조회. 모두 0이어야 맞다.

    orders를 주면 강제 종료 실험의 고정 기대값(주문 수, 품목 3개, 순번 4개)도 본다. outbox가 False면(직접 전송)
    비어 있는 outbox_event를 보는 조회를 뺀다."""
    statements = {
        'missing_events': _unmatched(_FACTS, _RECEIVED),
        'excess_events': _unmatched(_RECEIVED, _FACTS),
        'order_status_mismatch':
            f'SELECT COUNT(*) FROM {_EXPECTED} WHERE NOT (o.payment_id <=> p.id) OR o.status <> '
            "CASE WHEN p.id IS NULL THEN 'PAYMENT_PENDING' WHEN c.total IS NULL THEN 'PAID' "
            "WHEN c.total = o.amount THEN 'CANCELED' ELSE 'PARTIALLY_CANCELED' END",
        'canceled_amount_mismatch':
            f'SELECT COUNT(*) FROM {_EXPECTED} WHERE o.canceled_amount <> COALESCE(c.total, 0)',
        'item_mismatch':
            'SELECT COUNT(*) FROM order_lab.order_item i JOIN order_lab.orders o ON o.id = i.order_id '
            f'LEFT JOIN {_CANCELED_ITEMS} k ON k.reg = o.registration_id AND k.item_ref = i.item_ref '
            'WHERE (i.canceled_at IS NULL) <> (k.reg IS NULL)',
    }
    if orders is not None:
        items, events = orders * len(cancel_kill.ITEMS), orders * (len(cancel_kill.ITEMS) + 1)
        statements.update({
            'orders_not_canceled':
                f"SELECT ABS(COUNT(*) - {orders}) + COALESCE(SUM(status <> 'CANCELED'), 0) FROM order_lab.orders",
            'items_not_canceled':
                f'SELECT ABS(COUNT(*) - {items}) + COALESCE(SUM(canceled_at IS NULL), 0) FROM order_lab.order_item',
            'amount_not_full': 'SELECT COUNT(*) FROM order_lab.orders WHERE canceled_amount <> amount',
            # 순번은 주문 안에서 유일하므로 개수, 최소, 최대가 맞으면 1부터 4까지 하나씩이다
            'sequence_mismatch':
                f'SELECT ABS(COUNT(*) - {orders}) + COALESCE(SUM(NOT (n = 4 AND low <=> 1 AND high <=> 4)), 0) FROM '
                '(SELECT COUNT(i.id) AS n, MIN(i.sequence) AS low, MAX(i.sequence) AS high FROM order_lab.orders o '
                'LEFT JOIN order_lab.inbox_event i ON i.order_id = o.id GROUP BY o.id) t',
        })
        if outbox:
            statements.update({
                'outbox_not_sent_count':
                    f"SELECT ABS(COUNT(*) - {events}) FROM payment_lab.outbox_event WHERE state = 'SENT'",
                'inbox_count': f'SELECT ABS(COUNT(*) - {events}) FROM order_lab.inbox_event',
            })
    if outbox:
        statements.update({
            'event_id_mismatch':
                f'SELECT (SELECT COUNT(*) FROM payment_lab.outbox_event e LEFT JOIN order_lab.inbox_event i '
                f'ON i.event_id = {_EVENT_ID} WHERE i.id IS NULL) + (SELECT COUNT(*) FROM order_lab.inbox_event i '
                f'LEFT JOIN (SELECT {_EVENT_ID} AS event_id FROM payment_lab.outbox_event e) s '
                'ON s.event_id = i.event_id WHERE s.event_id IS NULL)',
            'outbox_pending': "SELECT COUNT(*) FROM payment_lab.outbox_event WHERE state = 'PENDING'",
            'outbox_parked': "SELECT COUNT(*) FROM payment_lab.outbox_event WHERE state = 'PARKED'",
        })
    return statements


def audit_sql(statements):
    """여러 검산을 한 번에 보내는 SQL. 결과의 각 행은 (이름, 수)다."""
    return ';'.join(f"SELECT '{key}', ({query})" for key, query in statements.items()) + ';'


def run_audit(statements):
    return {key: int(value) for key, value in environment.sql(audit_sql(statements), 'mysql')}


def require_schema(mode):
    """앱이 뜬 뒤의 스키마가 방식과 맞는지 본다. 주문 반영이 없는 전의 jar에만 outbox_event가 없다."""
    found = int(environment.scalar('SELECT COUNT(*) FROM information_schema.tables '
                                   "WHERE table_schema = 'payment_lab' AND table_name = 'outbox_event'", 'mysql'))
    if bool(found) == (mode == 'before'):
        state = '있습니다' if found else '없습니다'
        raise SystemExit(f'--mode {mode}인데 outbox_event 표가 {state}. jar가 방식과 다릅니다')


def outbox_event_count():
    return int(environment.scalar('SELECT COUNT(*) FROM outbox_event'))


def event_counts():
    paid = "SELECT COUNT(*) FROM payment p WHERE p.status IN ('PAID', 'CANCELING', 'CANCELED')"
    return {'facts': int(environment.scalar(f'SELECT COUNT(*) FROM payment p WHERE {_PAID}')),
            'paid_payments': int(environment.scalar(paid)), 'outbox_events': outbox_event_count()}


def missing_count(deadline):
    """deadline(에포크 초)까지 주문 서비스가 받은 것만 반영으로 센 누락 수."""
    received = f'{_RECEIVED[:-1]} WHERE i.received_at <= FROM_UNIXTIME({deadline:.6f}))'
    return int(environment.scalar(_unmatched(_FACTS, received), 'mysql'))


def last_received(deadline):
    return float(environment.scalar('SELECT COALESCE(UNIX_TIMESTAMP(MAX(received_at)), 0) FROM order_lab.inbox_event '
                                    f'WHERE received_at <= FROM_UNIXTIME({deadline:.6f})', 'mysql'))


def late_count(deadline):
    return int(environment.scalar('SELECT COUNT(*) FROM order_lab.inbox_event '
                                  f'WHERE received_at > FROM_UNIXTIME({deadline:.6f})', 'mysql'))


def delivered_before(main_start, killed_at):
    """본 구간의 시작부터 죽이기 조금 전까지 완료된 결제 수와, 그 가운데 죽이기 전에 주문 서비스가 받은 수."""
    completed = (f'(SELECT {_REG} AS reg FROM payment_lab.payment p WHERE {_PAID} '
                 f'AND p.updated_at >= FROM_UNIXTIME({main_start:.6f}) '
                 f'AND p.updated_at < FROM_UNIXTIME({killed_at - IN_FLIGHT_SECONDS:.6f}))')
    received = (f'{_RECEIVED[:-1]} WHERE i.sequence = 1 '
                f'AND i.received_at < FROM_UNIXTIME({killed_at:.6f}))')
    row = environment.sql(f'SELECT COUNT(*), COUNT(r.reg) FROM {completed} p LEFT JOIN {received} r ON r.reg = p.reg',
                          'mysql')[0]
    return {'completed': int(row[0]), 'received': int(row[1])}


# ---- 프록시와 주문 API ----

class OrderProxy(faults.Proxy):
    """OrderProxy.java를 띄운다. port에 0을 주면 빈 포트를 쓴다."""

    def __init__(self, port, upstream, delay_millis, log):
        super().__init__(port, upstream)
        self.delay_millis = delay_millis
        self.record = pathlib.Path(log)

    def __enter__(self):
        command = [environment.java(), str(environment.HERE / 'OrderProxy.java'), str(self.port), self.upstream,
                   str(self.delay_millis), str(self.record)]
        self.process = subprocess.Popen(command, stdout=subprocess.PIPE, text=True)
        line = self.process.stdout.readline()
        if not line.startswith('listening '):
            self.__exit__(None, None, None)
            raise SystemExit('주문 프록시가 뜨지 않았습니다')
        self.port = int(line.split()[1])
        return self


def read_proxy_log(path):
    """기록의 줄들. 쓰는 중인 마지막 줄(줄바꿈 없음)은 뺀다."""
    path = pathlib.Path(path)
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text().split('\n')[:-1]]


def place_order(n):
    """cancel_kill의 주문 n을 주문 서비스의 API로 만든다."""
    items, coupon, amount, _ = cancel_kill.order(n)
    body = {'memberId': cancel_kill.member_of(n), 'amount': amount, 'couponDiscount': coupon,
            'items': [{'itemRef': ref, 'listAmount': price, 'productDiscount': discount}
                      for ref, price, discount in items]}
    request = urllib.request.Request(
        f'{environment.ORDER_URL}/v1/orders/ONLINE/C-{n}', data=json.dumps(body).encode(), method='PUT',
        headers={'Content-Type': 'application/json', 'X-Client-Token': environment.ORDER_CLIENT_TOKEN})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            status = response.status
    except urllib.error.HTTPError as error:
        status = error.code
    if status != 201:
        raise SystemExit(f'주문 C-{n}을 만들지 못했습니다: {status}')


def place_orders():
    # 지연 예약과 검산이 결제 DB의 orders.id = n + 1에 기대므로 하나씩 만든다
    for n in range(cancel_kill.ORDERS):
        place_order(n)
    ordered = environment.scalar("SELECT COUNT(*) FROM orders WHERE order_ref = CONCAT('C-', id - 1)")
    if int(ordered) != cancel_kill.ORDERS:
        raise SystemExit(f'결제 DB의 주문 번호가 만든 순서와 다릅니다: {ordered}/{cancel_kill.ORDERS}')


# ---- 공통 ----

def payment_app(args, log, url):
    """주문 서비스로 보내는 결제 앱. url이 None(전)이면 주문 서비스 설정을 주지 않는다."""
    if url is None:
        return environment.App(args.jar, log, environment.MOCK_URL['A'])
    return environment.App(args.jar, log, environment.MOCK_URL['A'],
                           [f'--payment.outbox.order-service-url={url}'],
                           env={'PAYMENT_ORDER_REGISTRATION_TOKEN': environment.ORDER_REGISTRATION_TOKEN,
                                'ORDER_PAYMENT_EVENT_TOKEN': environment.PAYMENT_EVENT_TOKEN})


def prepare(args, ports, faults_off):
    """띄우기 전의 확인. 결과 파일 경로, 로그 경로를 만드는 함수, 시계 차이를 돌려준다."""
    for jar in (args.jar, args.order_jar):
        if not pathlib.Path(jar).is_file():
            raise SystemExit(f'jar가 없습니다: {jar}')
    environment.require_free_ports(ports)
    environment.require_free_disk()
    environment.require_mocks(faults_off=faults_off)
    skew = environment.clock_skew()
    environment.require_clock_skew(skew)

    def work(suffix):
        path = environment.WORK / f'{args.label}.{suffix}'
        path.unlink(missing_ok=True)
        return path

    result_file = environment.WORK / 'results' / f'{args.label}.json'
    # 지난 측정의 것을 이번 것으로 읽지 않게 지운다
    result_file.unlink(missing_ok=True)
    environment.WORK.mkdir(parents=True, exist_ok=True)
    if shutil.which('caffeinate'):
        subprocess.Popen(['caffeinate', '-i', '-w', str(os.getpid())])
    return result_file, work, skew


def describe(args):
    return {**environment.describe(args.jar), 'order_heap': environment.ORDER_HEAP,
            'order_service': environment.jar_info(args.order_jar)}


def finish(args, result, result_file, skew):
    """시계를 다시 보고 결과를 남긴다. 판정이 없는 회차(직접 전송)는 유효하면 0으로 끝난다."""
    verdict = result['verdict']
    end_skew = environment.clock_skew()
    if abs(end_skew) > environment.MAX_SKEW_SECONDS:
        verdict.update(valid=False, passed=False if verdict['passed'] is not None else None)
        verdict['failed'].append('시계 차이가 1초를 넘었습니다')
    passed = None if verdict['passed'] is None else bool(verdict['valid'] and verdict['passed'])
    result = {'passed': passed, 'command': args.command, 'mode': args.mode, 'args': vars(args), **result,
              'finished_at': time.time(), 'clock_skew_seconds': [skew, end_skew]}
    cancel_kill.save(result, result_file)
    print(f'합격: {passed} (유효 {verdict["valid"]})')
    for reason in verdict['failed']:
        print(f'실패: {reason}')
    for key in ('kill_states', 'event_counts', 'order_audit', 'reflected_after_seconds', 'late_events',
                'delivered_before_kill', 'load', 'outage_p95_ms', 'backlog',
                'connections', 'delivery_lag'):
        if key in result:
            print(f'{key}: {json.dumps(result[key], ensure_ascii=False)}')
    print(f'결과: {result_file}')
    return 0 if verdict['valid'] and passed is not False else 1


# ---- 강제 종료 ----

@contextlib.contextmanager
def _orders(count):
    """cancel_kill의 주문 수를 잠깐 바꾼다."""
    previous, cancel_kill.ORDERS = cancel_kill.ORDERS, count
    try:
        yield
    finally:
        cancel_kill.ORDERS = previous


def wait_delivered(mode, ready):
    """모든 취소가 끝난 뒤 Outbox가 비거나(직접 전송은 마지막 확정 뒤 60초) 재시작 뒤의 기한이 될 때까지 기다린다.
    기다린 결과를 돌려준다."""
    started = time.time()
    # 다시 띄우지 못한 회차는 보낼 앱이 없거나 이미 무효라 오래 기다리지 않는다
    deadline = ready + cancel_kill.DEADLINE_SECONDS if ready else started + 10
    if mode == 'direct':
        last = environment.scalar('SELECT COALESCE(UNIX_TIMESTAMP(MAX(completed_at)), 0) FROM payment_cancel')
        time.sleep(max(0, min(float(last) + DIRECT_SETTLE_SECONDS, deadline) - time.time()))
        return {'waited_seconds': round(time.time() - started, 3)}
    while True:
        pending = int(environment.scalar("SELECT COUNT(*) FROM outbox_event WHERE state = 'PENDING'"))
        if not pending or time.time() >= deadline:
            break
        time.sleep(1)
    # 기한 뒤에 보낸 것은 검산할 때 SENT여도 기한 안에 반영한 것이 아니다
    late = int(environment.scalar("SELECT COUNT(*) FROM outbox_event WHERE state = 'PENDING' "
                                  f'OR sent_at > FROM_UNIXTIME({deadline:.6f})'))
    return {'waited_seconds': round(time.time() - started, 3), 'pending_at_end': pending, 'after_deadline': late}


def outbox_kill(args):
    result_file, work, skew = prepare(
        args, (environment.APP_PORT, environment.MANAGEMENT_PORT, environment.ORDER_PORT,
               environment.ORDER_PROXY_PORT), faults_off=False)
    app_log, order_log, proxy_log = work('app.log'), work('order.log'), work('order-proxy.log')
    seen = {'kill_at': None, 'pending': [], 'proxy': []}

    def before_kill():
        seen['kill_at'] = time.time()

    def while_down():
        seen['pending'] = [row[0] for row in environment.sql(
            "SELECT event_id FROM outbox_event WHERE state = 'PENDING' ORDER BY id")]
        seen['proxy'] = read_proxy_log(proxy_log)

    started = time.time()
    outbox = args.mode == 'outbox'
    with cancel_kill.mock_faults(), _orders(args.orders):
        environment.reset_databases()
        environment.reset_order_database()
        with environment.OrderApp(args.order_jar, order_log) as order_app:
            order_app.start()
            url = f'http://127.0.0.1:{environment.ORDER_PROXY_PORT}'
            with OrderProxy(environment.ORDER_PROXY_PORT, environment.ORDER_URL, PROXY_DELAY_MILLIS, proxy_log), \
                    payment_app(args, app_log, url) as app:
                app.start()
                require_schema(args.mode)
                described = describe(args)
                measured = cancel_kill.experiment(app, seed=place_orders, before_kill=before_kill,
                                                  while_down=while_down)
                delivery = wait_delivered(args.mode, measured['restarted_at'])
                order_audit = run_audit(audit_statements(args.orders, outbox))
                outbox_events = outbox_event_count()

    payment_side = measured.pop('verdict')
    states = kill_states(seen['pending'], seen['proxy'], seen['kill_at'])
    if outbox:
        verdict = outbox_verdict({**order_audit, **states, 'after_deadline': delivery['after_deadline'],
                                  'payment_side_failed': len(payment_side['failed'])})
        if not payment_side['valid']:
            verdict.update(valid=False, passed=False)
            verdict['failed'] += payment_side['failed']
    else:
        # 직접 전송에는 합격 기준이 없다. 어긋난 수를 적고, 회차가 성립했는지만 본다
        verdict = {'valid': payment_side['valid'], 'passed': None, 'failed': list(payment_side['failed'])}
    proxy = read_proxy_log(proxy_log)
    for reason in (jar_problem(args.mode, outbox_events), kill_delivery_problem(proxy, seen['kill_at'])):
        if reason:
            invalidate(verdict, reason)
    result = {'started_at': started, 'environment': described, 'verdict': mark_reduced(verdict, args),
              'payment_side': payment_side, 'order_audit': order_audit,
              'kill_states': {**states, 'pending_while_down': len(seen['pending'])} if outbox else None,
              'kill_sent_at': seen['kill_at'], 'delivery': delivery,
              'proxy_requests': sum('receivedAt' in line for line in proxy), **measured}
    return finish(args, result, result_file, skew)


# ---- 부하 ----

def wait_main_started(load, warm):
    deadline = time.monotonic() + warm + channel.MARK_SLACK_SECONDS
    while (started := load.main_started()) is None:
        if load.process.poll() is not None or time.monotonic() >= deadline:
            raise SystemExit(f'본 구간의 시작을 보지 못했습니다. {load.log_file}를 보세요')
        time.sleep(0.1)
    return started


class Background:
    """함수를 데몬 스레드에서 돌린다. 본 흐름이 예외나 신호로 빠져나갈 때 끝나기를 기다리지 않아,
    그 함수가 자는 동안에도 k6와 앱이 바로 내려간다."""

    def __init__(self, function, *args):
        self.value = self.error = None

        def run():
            try:
                self.value = function(*args)
            except BaseException as error:
                self.error = error

        self.thread = threading.Thread(target=run, daemon=True)
        self.thread.start()

    def result(self):
        self.thread.join()
        if self.error:
            raise self.error
        return self.value


def _ended_at(load):
    """k6가 끝난 시각. 끝난 것을 늦게 봐도 같도록 요약 파일의 시각을 쓴다. 요약이 없으면 지금이다."""
    try:
        return load.summary_file.stat().st_mtime
    except OSError:
        return time.time()


def wait_backlog(load, ready):
    """주문 서비스가 준비되기 전에 만들어진 이벤트가 모두 SENT가 될 때까지 0.5초마다 센다.
    부하가 끝나고 120초까지 SENT가 되지 못한 것이 있으면 해소되지 않은 것이고 그 수를 돌려준다."""
    backlog = f'SELECT COUNT(*) FROM outbox_event WHERE created_at < FROM_UNIXTIME({ready:.6f}) AND '
    first = int(environment.scalar(backlog + "state <> 'SENT'"))
    remaining, deadline = first, None
    while True:
        if deadline is None and load.process.poll() is not None:
            deadline = _ended_at(load) + REFLECT_SECONDS
        if not remaining or (deadline is not None and time.time() >= deadline):
            break
        time.sleep(BACKLOG_POLL_SECONDS)
        remaining = int(environment.scalar(backlog + "state <> 'SENT'"))
    if deadline is not None:
        # 늦게 세어 0이어도 기한 뒤에 보낸 것이 있으면 기한 안에 해소한 것이 아니다
        remaining = int(environment.scalar(
            backlog + f"(state <> 'SENT' OR sent_at > FROM_UNIXTIME({deadline:.6f}))"))
    if remaining:
        return {'at_ready': first, 'seconds': None, 'unresolved': '해소되지 않음', 'remaining': remaining}
    # 센 때가 아니라 마지막 이벤트를 보낸 때까지다
    last_sent = float(environment.scalar('SELECT COALESCE(UNIX_TIMESTAMP(MAX(sent_at)), 0) FROM outbox_event '
                                         f'WHERE created_at < FROM_UNIXTIME({ready:.6f})'))
    return {'at_ready': first, 'seconds': round(max(0, last_sent - ready), 3), 'remaining': 0}


def reflect_deadline(mode, load_ended):
    return load_ended + (DIRECT_SETTLE_SECONDS if mode == 'direct' else REFLECT_SECONDS)


def wait_reflected(mode, load_ended):
    """(기한까지 주문에 반영되지 않은 결제 수, 부하가 끝난 뒤 마지막으로 받기까지의 초).
    직접 전송은 60초 뒤에 한 번 센다. 언제 세든 기한 뒤에 받은 것은 반영으로 치지 않는다."""
    deadline = reflect_deadline(mode, load_ended)
    if mode == 'direct':
        time.sleep(max(0, deadline - time.time()))
        return missing_count(deadline), None
    while True:
        last = time.time() >= deadline
        missing = missing_count(deadline)
        if not missing:
            return 0, round(max(0, last_received(deadline) - load_ended), 3)
        if last:
            return missing, None
        time.sleep(1)


def connection_stats(window_result, started):
    """본 구간에서 늘어난 커넥션 대여 수와 획득 p95(channel.py의 방식)."""
    _, window, before, after, reason = window_result
    reason = reason or channel.bucket_reason(before, after)
    borrowed = None if reason else after[float('inf')] - before[float('inf')]
    return {'borrowed': borrowed, 'borrowed_per_request': None if reason or not started else borrowed / started,
            'acquire_p95_ms': None if reason else channel.added_percentile_ms(before, after, 0.95),
            'reason': reason, 'window': window}


def lag_rows(since):
    return [(float(created), float(received)) for created, received in environment.sql(
        'SELECT UNIX_TIMESTAMP(e.created_at), UNIX_TIMESTAMP(i.received_at) FROM payment_lab.outbox_event e '
        f'JOIN order_lab.inbox_event i ON i.event_id = {_EVENT_ID} '
        f'WHERE e.created_at >= FROM_UNIXTIME({since:.6f})', 'mysql')]


def load_experiment(args, outage):
    environment.require_k6()
    ports = (environment.APP_PORT, environment.MANAGEMENT_PORT, environment.ORDER_PORT)
    result_file, work, skew = prepare(args, ports, faults_off=True)
    app_log, order_log = work('app.log'), work('order.log')
    csv_file = work('k6.csv') if outage else None
    ordered = args.mode != 'before'
    started = time.time()
    environment.reset_databases()
    environment.reset_order_database()
    order_app = environment.OrderApp(args.order_jar, order_log)
    extra = {}
    with order_app, payment_app(args, app_log, environment.ORDER_URL if ordered else None) as app:
        if ordered:
            order_app.start()
        app.start()
        require_schema(args.mode)
        environment.seed_orders(registered=ordered)
        if ordered:
            environment.copy_orders_to_order_service()
        described = describe(args)
        with environment.Load(args.label, args.rps, args.seconds, args.warm, mark=True,
                              csv_file=csv_file) as load:
            window = Background(channel.read_window, load, args.warm, args.seconds)
            main_start = wait_main_started(load, args.warm)
            if outage:
                time.sleep(max(0, main_start + args.kill_at - time.time()))
                killed_at = time.time()
                order_app.kill()
                time.sleep(max(0, killed_at + args.down - time.time()))
                ready = order_app.start()
                extra.update(killed_at=killed_at, ready_at=ready, outage_seconds=round(ready - killed_at, 3),
                             backlog=wait_backlog(load, ready) if args.mode == 'outbox' else None)
            load.wait(args.warm + args.seconds + 120 + REFLECT_SECONDS)
            # 밀린 이벤트를 기다린 뒤라면 실제로 끝난 때보다 늦을 수 있어 요약 파일의 시각을 쓴다
            load_ended = load.summary_file.stat().st_mtime
            window_result = window.result()
        summary = load.result()
        missing = reflected_after = order_audit = counts = late = delivery = None
        if ordered:
            missing, reflected_after = wait_reflected(args.mode, load_ended)
        drained = faults.drain()
        if ordered:
            order_audit = run_audit(audit_statements(outbox=args.mode == 'outbox'))
            counts = event_counts()
            late = late_count(reflect_deadline(args.mode, load_ended))
        if outage and args.mode == 'direct':
            delivery = delivered_before(main_start, extra['killed_at'])
        checked = audit.run()
        lag = delivery_lag(lag_rows(main_start)) if args.mode == 'outbox' else None

    samples = []
    if outage:
        with open(csv_file, newline='') as lines:
            samples = paid_samples(lines)
    outage_p95 = window_p95(samples, extra.get('killed_at'), extra.get('ready_at'))
    if outage:
        extra.update(outage_p95_ms=outage_p95,
                     outage_samples=sum(extra['killed_at'] <= at <= extra['ready_at'] for at, _ in samples))
    verdict = judge_load(args.mode, outage, summary, missing, outage_p95, order_audit, counts, extra.get('backlog'),
                         checked['passed'], drained, delivery)
    connections = connection_stats(window_result, summary['started'])
    result = {'started_at': started, 'environment': described, 'verdict': mark_reduced(verdict, args),
              'load': summary, 'load_ended_at': load_ended, 'main_started_at': main_start, **extra,
              'unreflected_payments': missing, 'reflected_after_seconds': reflected_after, 'late_events': late,
              'delivered_before_kill': delivery,
              'event_counts': counts, 'order_audit': order_audit, 'connections': connections, 'delivery_lag': lag,
              'audit': checked, 'drained': drained}
    return finish(args, result, result_file, skew)


def order_outage(args):
    return load_experiment(args, outage=True)


def order_cost(args):
    return load_experiment(args, outage=False)


# ---- 막힌 이벤트의 선점 비용 ----

# OutboxStore의 CLAIMABLE, CANDIDATES와 같은 문장이다. 단위 테스트가 소스와 견준다
CLAIMABLE = ("e.state = 'PENDING' AND e.next_attempt_at <= ?"
             ' AND (e.lease_until IS NULL OR e.lease_until < ?)'
             ' AND NOT EXISTS (SELECT 1 FROM outbox_event p'
             " WHERE p.payment_id = e.payment_id AND p.sequence < e.sequence AND p.state <> 'SENT')")
CANDIDATES = ('SELECT e.id, e.next_attempt_at FROM outbox_event e WHERE '
              + CLAIMABLE + ' AND e.next_attempt_at >= ? AND (e.next_attempt_at > ?'
              ' OR (e.next_attempt_at = ? AND e.id > ?)) ORDER BY e.next_attempt_at, e.id LIMIT ?')
# 설정의 기본 묶음 크기
BATCH_SIZE = 10


def candidates_sql(now, limit):
    """첫 후보 읽기. 자리표시자를 OutboxStore.claim이 처음 넘기는 값으로 채운다."""
    at, epoch = f"'{now}'", "'1970-01-01 00:00:00'"
    # CLAIMABLE의 지금 시각 둘, 앞 후보의 시각 셋과 ID, 개수다
    values = (at, at, epoch, epoch, epoch, '0', str(limit))
    parts = CANDIDATES.split('?')
    return ''.join(part + value for part, value in zip(parts, values)) + parts[-1]


def _blocked_rows(count):
    """격리된 첫 이벤트와 그 뒤의 PENDING 이벤트를 count개 결제에 넣고, 그보다 늦은 시각에 보낼 수 있는 것
    BATCH_SIZE개를 더한다. 표만 채우므로 외래 키 검사를 끈다."""
    insert = ('INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id, payload, state, '
              'attempt_count, next_attempt_at, created_at) ')

    def rows(first, number, payment, sequence, event_type, cancel, state, age):
        if not number:
            return ''
        return (f'{insert}WITH RECURSIVE s(n) AS (SELECT {first} UNION ALL SELECT n + 1 FROM s '
                f"WHERE n < {first + number - 1}) SELECT UUID(), {payment}, {sequence}, '{event_type}', {cancel}, "
                f"'{{}}', '{state}', 0, UTC_TIMESTAMP(6) - INTERVAL {age} SECOND, UTC_TIMESTAMP(6) FROM s;")

    return ('SET SESSION foreign_key_checks = 0;'
            f'SET SESSION cte_max_recursion_depth = {count + BATCH_SIZE + 1};'
            'DELETE FROM outbox_event;'
            + rows(1, count, 'n', 1, 'PAYMENT_PAID', 'NULL', 'PARKED', 120)
            + rows(1, count, 'n', 2, 'PAYMENT_CANCELED', 'n', 'PENDING', 60)
            + rows(count + 1, BATCH_SIZE, 'n', 1, 'PAYMENT_PAID', 'NULL', 'PENDING', 1)
            + 'ANALYZE TABLE outbox_event;')


def outbox_blocked(args):
    if not pathlib.Path(args.jar).is_file():
        raise SystemExit(f'jar가 없습니다: {args.jar}')
    environment.require_free_ports((environment.APP_PORT, environment.MANAGEMENT_PORT))
    environment.require_mocks()
    result_file = environment.WORK / 'results' / f'{args.label}.json'
    result_file.unlink(missing_ok=True)
    app_log = environment.WORK / f'{args.label}.app.log'
    app_log.unlink(missing_ok=True)
    started = time.time()
    environment.reset_databases()
    # 스키마만 만들고 내린다. 전송 작업자가 도는 채로 재지 않는다
    with environment.App(args.jar, app_log, environment.MOCK_URL['A']) as app:
        app.start()
        described = environment.describe(args.jar)
    runs = []
    for count in args.counts:
        environment.sql(_blocked_rows(count))
        now = environment.scalar('SELECT UTC_TIMESTAMP(6)')
        query = candidates_sql(now, BATCH_SIZE)
        session = 'SET SESSION transaction_isolation = \'READ-COMMITTED\';'
        timed = (f'SET @started = SYSDATE(6); {query};'
                 "SELECT 'elapsed', TIMESTAMPDIFF(MICROSECOND, @started, SYSDATE(6));")
        output = environment.sql(session + timed * args.repeats)
        micros = [int(row[1]) for row in output if row[0] == 'elapsed']
        returned = (len(output) - len(micros)) / args.repeats
        if returned != BATCH_SIZE:
            raise SystemExit(f'후보가 {BATCH_SIZE}건이어야 하는데 {returned:g}건입니다(막힌 뒤 이벤트 {count}건). '
                             '넣은 자료나 조회가 잘못됐습니다')
        plan = environment.sql(f'{session} EXPLAIN ANALYZE {query};')
        runs.append({'blocked': count, 'returned': int(returned),
                     'median_ms': statistics.median(micros) / 1000, 'min_ms': min(micros) / 1000,
                     'max_ms': max(micros) / 1000,
                     # mysql -B는 계획의 줄바꿈을 글자 \n으로 남긴다
                     'plan': plan[0][0].split('\\n')})
        print(f'막힌 뒤 이벤트 {count}건: 후보 {returned:g}건, 중앙값 {runs[-1]["median_ms"]}ms '
              f'(최소 {runs[-1]["min_ms"]}, 최대 {runs[-1]["max_ms"]}, {args.repeats}회)')
    cancel_kill.save({'command': args.command, 'args': vars(args), 'started_at': started, 'finished_at': time.time(),
                      'environment': described, 'batch_size': BATCH_SIZE, 'runs': runs}, result_file)
    print(f'결과: {result_file}')
    return 0


COMMANDS = {'outbox-kill': outbox_kill, 'order-outage': order_outage, 'order-cost': order_cost,
            'outbox-blocked': outbox_blocked}

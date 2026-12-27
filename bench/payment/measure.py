"""판정과 알림 수집. 판정 함수는 DB를 모르는 순수 함수다. 시각은 모두 에포크 초다."""
import json
import math
import re
import urllib.parse
import urllib.request
from datetime import datetime

# 유효 기한. 이보다 일찍 '기록 없음'을 미처리로 확정하면 안 된다
WINDOW_SECONDS = 300
TARGET_SECONDS = 60
TARGET_RATIO = 0.95
TARGET_P95_MS = 500
UNRESOLVED = ('SENDING', 'UNKNOWN')

# 설계 5.8의 알림 여섯 개를 이루는 비교의 왼쪽 식. 규칙 파일에 그대로 있는지 단위 테스트가 확인한다
_RESULTS = 'payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL"'
ALERT_EXPRESSIONS = {
    'RecoveryStuck': 'max by (task_type) (payment_recovery_overdue_age_max_seconds)',
    'RecoveryClaimFailing': 'payment_recovery_claim_consecutive_failures',
    'CircuitOpened.transitions':
        'sum by (instance, provider) (increase(payment_gateway_circuit_transitions_total{to="OPEN"}[5m]))',
    'CircuitOpened.state':
        'max by (instance, provider) (payment_gateway_circuit_state{state=~"OPEN|FORCED_OPEN"})',
    'AuthorizationFailureRatioHigh.ratio':
        f'sum by (provider) (increase({_RESULTS},result=~"UNKNOWN|NOT_SENT"}}[5m]))'
        f' / sum by (provider) (increase({_RESULTS}}}[5m]))',
    'AuthorizationFailureRatioHigh.calls': f'sum by (provider) (increase({_RESULTS}}}[5m]))',
    'PaymentApiSlow': 'histogram_quantile(0.95, sum by (le) '
                      '(rate(http_server_requests_seconds_bucket{method="POST",uri="/v1/payments"}[5m])))',
    'ConnectionPoolExhausted': 'hikaricp_connections_pending',
}
MIN_CALLS = 20


# ---- 판정 ----

def cohort(rows, released):
    """장애를 푸는 순간에 미확정이던 시도. rows는 (id, 생성, 상태, updated_at)."""
    return [row[0] for row in rows
            if row[1] < released and (row[2] in UNRESOLVED or row[3] >= released)]


def percentile(ordered, ratio):
    return ordered[math.ceil(len(ordered) * ratio) - 1] if ordered else None


def judge(released, attempts, records, minimum=None, exactly=None, count_only_below_minimum=False):
    """1분 내 확정 비율. attempts는 (id, 확정 시각 또는 None), records는 {id: (상태, 기록 시각)}.

    시작은 장애를 푼 시각과 결제사가 기록한 시각 중 늦은 쪽이다. 결과(APPROVED·DECLINED)가 없는 것은
    분모에서 빼고 따로 센다."""
    seconds, with_result, without_result, unresolved, unresolved_without = [], 0, 0, 0, 0
    for attempt, resolved in attempts:
        status, recorded = records.get(attempt, (None, None))
        if status not in ('APPROVED', 'DECLINED'):
            without_result += 1
            unresolved_without += resolved is None
            continue
        with_result += 1
        if resolved is None:
            unresolved += 1
        else:
            seconds.append(round(resolved - max(released, recorded), 6))
    seconds.sort()
    within = sum(value <= TARGET_SECONDS for value in seconds)
    ratio = within / with_result if with_result else None
    valid = with_result > 0
    rule = {'minimum': minimum, 'exactly': exactly, 'count_only_below_minimum': count_only_below_minimum}
    if exactly is not None:
        valid = len(attempts) == exactly and with_result == exactly
    elif minimum is not None and with_result < minimum:
        ratio = None if count_only_below_minimum else ratio
        valid = count_only_below_minimum
    return {'valid': valid, 'passed': None if ratio is None else valid and ratio >= TARGET_RATIO,
            'ratio': ratio, 'cohort': len(attempts), 'with_result': with_result, 'within_60': within,
            'without_result': without_result, 'unresolved': unresolved,
            'unresolved_without_result': unresolved_without,
            'p95': percentile(seconds, 0.95), 'max': seconds[-1] if seconds else None,
            'seconds': seconds, 'rule': rule}


def restart_verdict(leftover, unresolved):
    """R-5. 비율이 아니라 남은 SENDING이 모두 확정됐는지를 본다. 남은 것이 없으면 시험이 안 된 것이다."""
    valid = leftover > 0
    return {'valid': valid, 'passed': valid and unresolved == 0, 'leftover': leftover, 'unresolved': unresolved}


def window_violations(rows):
    """결제사에 결과가 없는 시도가 기한 뒤 미처리로 끝났는지. rows는 (id, 생성, 확정, 상태, 사유)."""
    return [attempt for attempt, created, resolved, status, reason in rows
            if status != 'NOT_SENT' or reason != 'CONFIRMED_NOT_PROCESSED'
            or resolved is None or resolved - created < WINDOW_SECONDS]


def load_summary(summary):
    """k6의 handleSummary 결과에서 판정에 쓰는 값만 뽑는다."""
    metrics = summary['metrics']
    responses = {}
    for name, metric in metrics.items():
        if name.startswith('resp_') and metric['values']['count']:
            code, state = name[len('resp_'):].split('_', 1)
            responses[f'{code}:{state}'] = metric['values']['count']
    paid = metrics.get('paid_ms', {}).get('values', {})
    return {'dropped': metrics.get('dropped_iterations', {}).get('values', {}).get('count', 0),
            'responses': responses, 'p50': paid.get('p(50)'), 'p95': paid.get('p(95)'),
            'p99': paid.get('p(99)'), 'max': paid.get('max')}


def load_verdict(dropped, responses, p95):
    """정상 부하. 버려진 요청이 있으면 무효이고, 201 PAID가 아닌 응답이 하나라도 있으면 목표 실패다."""
    valid = dropped == 0
    passed = valid and set(responses) == {'201:PAID'} and p95 is not None and p95 <= TARGET_P95_MS
    return {'valid': valid, 'passed': passed, 'dropped': dropped,
            'others': {key: count for key, count in responses.items() if key != '201:PAID'}}


# ---- 앱 로그 ----

def _log_time(line):
    return datetime.fromisoformat(line.split(' ', 1)[0]).timestamp()


def circuit_transitions(log):
    found = []
    for line in log.splitlines():
        match = re.search(r'회로 상태 전이 provider=(\S+) from=(\S+) to=(\S+)', line)
        if match:
            found.append({'at': _log_time(line), 'provider': match[1], 'from': match[2], 'to': match[3]})
    return found


def pulled_at(log):
    """밀린 조회를 처음 앞당긴 시각. 로그가 없으면 None이다."""
    for line in log.splitlines():
        if '밀린 복구 조회를 앞당겼습니다' in line:
            return _log_time(line)
    return None


# ---- 알림 ----

def maximum(series):
    values = [float(value) for item in series for _, value in item['values']]
    values = [value for value in values if math.isfinite(value)]
    return max(values) if values else None


def where_at_least(series, counts, minimum):
    """counts가 minimum 이상이던 시각의 값만 남긴다. 같은 라벨끼리 맞춘다."""
    enough = {(json.dumps(item['metric'], sort_keys=True), at)
              for item in counts for at, value in item['values'] if float(value) >= minimum}
    return [{'metric': item['metric'],
             'values': [point for point in item['values']
                        if (json.dumps(item['metric'], sort_keys=True), point[0]) in enough]}
            for item in series]


def alert_intervals(series, step):
    """ALERTS 시계열을 이어진 구간 [처음, 끝]의 목록으로 바꾼다."""
    result = []
    for item in series:
        intervals = []
        for at, _ in item['values']:
            if intervals and at - intervals[-1][1] <= step:
                intervals[-1][1] = at
            else:
                intervals.append([at, at])
        result.append({'labels': item['metric'], 'intervals': intervals})
    return result


def query_range(base, expression, start, end, step):
    query = urllib.parse.urlencode({'query': expression, 'start': start, 'end': end, 'step': step})
    with urllib.request.urlopen(f'{base}/api/v1/query_range?{query}', timeout=30) as response:
        return json.load(response)['data']['result']


def alerts(base, start, end, step=15):
    """알림의 상태별 구간과 비교의 왼쪽 값 최댓값."""
    series = {name: query_range(base, expression, start, end, step)
              for name, expression in ALERT_EXPRESSIONS.items()}
    maxima = {name: maximum(values) for name, values in series.items()}
    ratio = 'AuthorizationFailureRatioHigh.ratio'
    maxima[f'{ratio}.at_least_{MIN_CALLS}_calls'] = maximum(
        where_at_least(series[ratio], series['AuthorizationFailureRatioHigh.calls'], MIN_CALLS))
    return {'alerts': alert_intervals(query_range(base, 'ALERTS', start, end, step), step), 'maxima': maxima}

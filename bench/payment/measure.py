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
BACKLOG_SECONDS = 30
UNRESOLVED = ('SENDING', 'UNKNOWN')
# 결제사에 보내지 않고 끝낸 사유. 결제사의 결과를 기다릴 것이 없다
NEVER_SENT = ('CIRCUIT_OPEN', 'BULKHEAD_FULL', 'CONNECT_FAILED')
# Prometheus의 수집 간격과, 알림 기록을 믿을 수 있는 최소 수집 비율
SCRAPE_SECONDS = 15
MIN_SCRAPE_RATIO = 0.9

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
# 정상 부하에서는 하나도 켜지면 안 되는 알림(설계 5.8). 정산처럼 이 밖의 알림은 판정에 넣지 않는다
NORMAL_LOAD_ALERTS = frozenset(key.split('.')[0] for key in ALERT_EXPRESSIONS)


# ---- 판정 ----

def cohort(rows, released):
    """장애를 푸는 순간에 미확정이던 시도. rows는 (id, 생성, 상태, updated_at)."""
    return [row[0] for row in rows
            if row[1] < released and (row[2] in UNRESOLVED or row[3] >= released)]


def percentile(ordered, ratio):
    return ordered[math.ceil(len(ordered) * ratio) - 1] if ordered else None


def never_sent(status, reason):
    return status == 'NOT_SENT' and reason in NEVER_SENT


def judge(released, attempts, records, minimum=None, exactly=None, count_only_below_minimum=False, not_sent=()):
    """1분 내 확정 비율. attempts는 (id, 확정 시각 또는 None), records는 {id: (상태, 기록 시각)}.

    시작은 장애를 푼 시각과 결제사가 기록한 시각 중 늦은 쪽이다. 결과(APPROVED·DECLINED)가 없는 것은
    분모에서 빼고 따로 센다. not_sent는 결제사에 보내지 않은 시도의 ID라 어느 쪽에도 넣지 않는다.
    확정되지 않은 것이 남으면 p95와 max는 비우고 확정된 것만의 값을 resolved_*에 남긴다."""
    seconds, with_result, without_result, unresolved, unresolved_without = [], 0, 0, 0, 0
    for attempt, resolved in attempts:
        if attempt in not_sent:
            continue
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
            'not_sent': sum(attempt in not_sent for attempt, _ in attempts),
            'p95': None if unresolved else percentile(seconds, 0.95),
            'max': seconds[-1] if seconds and not unresolved else None,
            'resolved_p95': percentile(seconds, 0.95), 'resolved_max': seconds[-1] if seconds else None,
            'seconds': seconds, 'rule': rule}


def restart_verdict(leftover, unresolved):
    """R-5. 비율이 아니라 남은 SENDING이 모두 확정됐는지를 본다. 남은 것이 없으면 시험이 안 된 것이다."""
    valid = leftover > 0
    return {'valid': valid, 'passed': valid and unresolved == 0, 'leftover': leftover, 'unresolved': unresolved}


def backlog_verdict(judged, ready, pulled, done):
    """R-6. done은 넣은 작업 모두의 확정 시각(미확정은 None)이다. 앞당긴 뒤부터 모두 확정될 때까지가 30초 이내여야 한다."""
    resolved = sum(at is not None for at in done)
    # 시각의 정밀도(마이크로초)까지만 남겨 실수 오차를 지운다. 반올림은 표시에만 쓴다
    took = None if pulled is None or resolved < len(done) else round(max(done) - pulled, 6)
    verdict = dict(judged, resolved=resolved, pull_to_done_seconds=None if took is None else round(took, 3),
                   ready_to_pull_seconds=None if pulled is None else round(pulled - ready, 3))
    if pulled is None:
        verdict.update(valid=False, invalid_reason='앞당긴 로그를 찾지 못했습니다')
    verdict['passed'] = verdict['valid'] and took is not None and took <= BACKLOG_SECONDS
    return verdict


def window_violations(rows):
    """결제사에 결과가 없는 시도가 기한 뒤 미처리로 끝났는지. rows는 (id, 생성, 확정, 상태, 사유).
    보내지 않은 시도는 기한을 기다릴 까닭이 없어 보지 않는다."""
    return [attempt for attempt, created, resolved, status, reason in rows
            if not never_sent(status, reason)
            and (status != 'NOT_SENT' or reason != 'CONFIRMED_NOT_PROCESSED'
                 or resolved is None or resolved - created < WINDOW_SECONDS)]


def load_summary(summary, prefix=''):
    """k6의 handleSummary 결과에서 판정에 쓰는 값만 뽑는다. prefix가 pos_면 매장 지표를 읽는다.
    버려진 요청 수는 채널을 가리지 않은 합이다."""
    metrics = summary['metrics']
    responses = {}
    for name, metric in metrics.items():
        if name.startswith(f'{prefix}resp_') and metric['values']['count']:
            code, state = name[len(prefix) + len('resp_'):].split('_', 1)
            responses[f'{code}:{state}'] = metric['values']['count']
    paid = metrics.get(f'{prefix}paid_ms', {}).get('values', {})
    return {'dropped': metrics.get('dropped_iterations', {}).get('values', {}).get('count', 0),
            'started': metrics.get(f'{prefix}started', {}).get('values', {}).get('count', 0), 'responses': responses, 'p50': paid.get('p(50)'), 'p95': paid.get('p(95)'),
            'p99': paid.get('p(99)'), 'max': paid.get('max')}


def load_verdict(dropped, responses, p95):
    """정상 부하. 버려진 요청이 있거나 응답이 없으면 무효이고, 201 PAID가 아닌 응답이 하나라도 있으면 목표 실패다."""
    valid = dropped == 0 and sum(responses.values()) > 0
    passed = valid and set(responses) == {'201:PAID'} and p95 is not None and p95 <= TARGET_P95_MS
    return {'valid': valid, 'passed': passed, 'dropped': dropped,
            'others': {key: count for key, count in responses.items() if key != '201:PAID'}}


def load_problem(load):
    """부하를 근거로 쓸 수 없는 까닭. 없으면 None이다. load는 load_summary에 k6의 종료 상태를 더한 것이다."""
    if load['dropped']:
        return '버려진 요청이 있습니다'
    if not sum(load['responses'].values()):
        return '응답이 없습니다'
    # SIGINT로 끊으면 k6는 0이 아닌 코드로 끝난다
    if load['k6_exit_code'] != 0 and not load['interrupted']:
        return f'k6가 비정상 종료했습니다(종료 코드 {load["k6_exit_code"]})'
    return None


def unfinished_problem(load):
    """보낸 요청이 모두 응답으로 집계되지 않았으면 그 까닭. 부하를 SIGINT로 끊지 않는 측정(load, soak, slow)에만 쓴다."""
    unfinished = load['started'] - sum(load['responses'].values())
    return f'끝나지 않은 요청이 {unfinished}건 있습니다' if unfinished else None


def final_passed(verdict, audit, drained):
    """결과의 최종 합격. 판정, 검산, 남은 복구의 완료가 모두 맞아야 한다."""
    return bool(verdict['valid'] and verdict['passed'] is True and audit['passed'] and drained)


def scrape_coverage(samples, start, end, down=None):
    """측정 구간에서 수집이 성공한 횟수. samples는 up의 (시각, 값)이고 down은 앱이 내려가 있던 (시작, 끝)이다."""
    seconds = end - start - (down[1] - down[0] if down else 0)
    expected = int(seconds // SCRAPE_SECONDS)
    succeeded = sum(1 for at, value in samples
                    if start <= at <= end and value == 1 and not (down and down[0] <= at < down[1]))
    valid = expected > 0 and succeeded >= expected * MIN_SCRAPE_RATIO
    reason = None if valid else f'수집 성공이 {succeeded}회로 기대 {expected}회의 90%보다 적습니다'
    return {'valid': valid, 'reason': reason, 'up_samples': succeeded, 'up_expected': expected}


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


def firing_alerts(intervals):
    """alert_intervals의 결과에서 정상 부하의 알림 가운데 firing 구간이 있는 것의 이름. pending은 넣지 않는다."""
    return sorted({item['labels']['alertname'] for item in intervals or []
                   if item['labels'].get('alertstate') == 'firing'
                   and item['labels'].get('alertname') in NORMAL_LOAD_ALERTS})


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


def _get(base, path, parameters):
    query = urllib.parse.urlencode(parameters)
    with urllib.request.urlopen(f'{base}/api/v1/{path}?{query}', timeout=30) as response:
        return json.load(response)['data']['result']


def query_range(base, expression, start, end, step):
    return _get(base, 'query_range', {'query': expression, 'start': start, 'end': end, 'step': step})


def instant(base, expression, at=None):
    return _get(base, 'query', {'query': expression, **({} if at is None else {'time': at})})


UP = 'up{job="payment-lab"}'


def up_samples(base, start, end):
    """구간에 실제로 수집한 up 표본 (시각, 값). query_range는 빈 곳을 앞 값으로 채우므로 쓰지 않는다."""
    series = instant(base, f'{UP}[{math.ceil(end - start) + 1}s]', at=end)
    return [(float(at), float(value)) for item in series for at, value in item['values']]


def alerts(base, start, end, step=15):
    """알림의 상태별 구간과 비교의 왼쪽 값 최댓값."""
    series = {name: query_range(base, expression, start, end, step)
              for name, expression in ALERT_EXPRESSIONS.items()}
    maxima = {name: maximum(values) for name, values in series.items()}
    ratio = 'AuthorizationFailureRatioHigh.ratio'
    maxima[f'{ratio}.at_least_{MIN_CALLS}_calls'] = maximum(
        where_at_least(series[ratio], series['AuthorizationFailureRatioHigh.calls'], MIN_CALLS))
    return {'alerts': alert_intervals(query_range(base, 'ALERTS', start, end, step), step), 'maxima': maxima}

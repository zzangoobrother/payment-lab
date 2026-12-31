"""채널 격리 측정(Phase 6a 설계 6.1). 온라인과 매장 부하를 섞어 걸고 채널별로 나눠 센다."""
import re
import time
import urllib.request

import environment
import measure

# 결제사별 전체 동시 승인 한도. 매장 몫은 이 안에서 남긴다
TOTAL_CONCURRENT = 20
RESERVED_OPTION = '--payment.gateway.resilience.pos-reserved-concurrent-calls='
ONLINE_GAUGE = 'payment_gateway_bulkhead_online_available'
ACQUIRE = 'hikaricp_connections_acquire_seconds'
PENDING = 'hikaricp_connections_pending'
# 획득 시간 버킷을 정한 때보다 이만큼 넘게 늦게 읽으면 본 구간의 값으로 쓰지 않는다
MAX_LATE_SECONDS = 2
# 이웃한 경계 사이에서 늘어난 수가 거꾸로 줄어도 늘어난 전체(+Inf)의 이 비율까지는 받는다.
# Micrometer의 PrometheusTimer는 전체 건수와 구간별 건수를 따로 더하고 수집할 때 전체를 먼저 읽어,
# 부하 중에는 몇 건의 역전이 정상이다
MAX_BUCKET_REVERSAL_RATIO = 0.01
# 예열 뒤 본 구간의 첫 요청 표시를 기다리는 여유. k6가 VU를 미리 만드는 시간이 들어간다
MARK_SLACK_SECONDS = 120
# 본 구간의 결제. 예열의 주문은 번호로 가른다(load.js의 시작 번호)
MAIN = ("((p.channel = 'ONLINE' AND p.order_ref LIKE 'B-%' AND CAST(SUBSTRING(p.order_ref, 3) AS UNSIGNED) >= 100000) "
        "OR (p.channel = 'POS' AND p.order_ref LIKE 'P-%' AND CAST(SUBSTRING(p.order_ref, 3) AS UNSIGNED) >= 10000))")
_LEGS = 'payment_leg g ON g.payment_id = p.id'
_LIMITED = "a.status = 'NOT_SENT' AND a.not_sent_reason = 'BULKHEAD_FULL'"
# 결제마다 승인 시도 수와 한도에 걸린 시도 수를 센 뒤 묶는다. 시도가 없는 결제도 남긴다
PAYMENTS_SQL = (
    'SELECT channel, status, attempts, limited, COUNT(*) FROM ('
    f'SELECT p.channel, p.status, COUNT(a.id) AS attempts, COUNT(CASE WHEN {_LIMITED} THEN 1 END) AS limited '
    f"FROM payment p LEFT JOIN {_LEGS} LEFT JOIN payment_attempt a ON a.leg_id = g.id "
    f"AND a.operation = 'AUTHORIZE' WHERE {MAIN} GROUP BY p.id, p.channel, p.status"
    ') t GROUP BY channel, status, attempts, limited')
REJECTED_SQL = (
    f'SELECT p.channel, a.provider, COUNT(*) FROM payment p JOIN {_LEGS} '
    f"JOIN payment_attempt a ON a.leg_id = g.id AND a.operation = 'AUTHORIZE' "
    f'WHERE {_LIMITED} AND {MAIN} GROUP BY p.channel, a.provider')


def problem(load, failed):
    """측정이 깨진 까닭. 없으면 None이다. failed는 채널별 DB의 FAILED 결제 수다.
    FAILED 응답은 과부하의 결과라 까닭이 아니지만, DB와 수가 다르면 어느 한쪽을 잘못 센 것이다."""
    # 버려진 요청과 k6의 종료 상태는 두 채널을 합한 값이라 채널을 붙이지 않는다. 채널별 응답 유무는 아래에서 본다
    reason = measure.load_problem({**load, 'responses': {'합계': 1}})
    if reason:
        return reason
    for channel, part in (('ONLINE', load['online']), ('POS', load['pos'])):
        if part is None:
            continue
        merged = {**load, **part}
        # 코드 0은 전송에 실패한 것이라 '응답이 있다'에는 세지 않는다. 끝나지 않은 요청의 비교에는 넣는다
        answered = {key: count for key, count in part['responses'].items() if not key.startswith('0:')}
        reason = measure.load_problem({**merged, 'responses': answered}) or measure.unfinished_problem(merged)
        if reason:
            return f'{channel}: {reason}'
        responded = sum(count for key, count in part['responses'].items() if key.endswith(':FAILED'))
        if failed[channel] != responded:
            return f'{channel}: DB의 FAILED 결제 {failed[channel]}건과 k6의 FAILED 응답 {responded}건이 다릅니다'
    return None


def limit_failures(rows, rejected, started):
    """채널별 한도 실패. rows는 (채널, 상태, 시도 수, BULKHEAD_FULL 시도 수, 결제 수),
    rejected는 (채널, 결제사, BULKHEAD_FULL 시도 수), started는 {채널: 본 구간에서 보낸 요청 수}다."""
    result = {}
    for channel, sent in started.items():
        own = [(status, attempts, limited, count) for name, status, attempts, limited, count in rows
               if name == channel]
        failed = sum(count for status, _, _, count in own if status == 'FAILED')
        # 모든 시도가 한도에 걸린 실패만 한도 실패다. 다른 사유가 섞이면 그 밖의 실패다
        limited_failed = sum(count for status, attempts, limited, count in own
                             if status == 'FAILED' and attempts > 0 and attempts == limited)
        by_provider = {'A': 0, 'B': 0}
        by_provider.update({provider: count for name, provider, count in rejected if name == channel})
        result[channel] = {
            'failed': failed, 'limited': limited_failed, 'other_failed': failed - limited_failed,
            'limited_ratio': limited_failed / sent if sent else None,
            'failover_paid': sum(count for status, _, limited, count in own if status == 'PAID' and limited),
            'rejected_by_provider': by_provider}
    return result


def _samples(text, name):
    """수집 본문에서 이름이 name인 시계열의 (라벨, 값)."""
    for line in text.splitlines():
        match = re.match(rf'{re.escape(name)}\{{(.*)\}} (\S+)', line)
        if match:
            yield dict(re.findall(r'(\w+)="([^"]*)"', match[1])), float(match[2])


def buckets(text, name):
    """{le: 누적 수}. 라벨이 여럿이면 같은 le끼리 더한다."""
    found = {}
    for labels, value in _samples(text, f'{name}_bucket'):
        bound = float(labels['le'])
        found[bound] = found.get(bound, 0.0) + value
    return found


def gauges(text, name, label):
    return {labels[label]: value for labels, value in _samples(text, name)}


def bucket_reason(before, after):
    """두 버킷으로 늘어난 만큼을 계산할 수 없는 까닭. 없으면 None이다.
    한쪽이 비었거나 경계가 다르면 예열까지 섞인 누적값이 되고, 누적 수가 줄었으면 앱이 다시 뜬 것이다.
    늘어난 수가 경계 순으로 크게 줄면 서로 모순된 값이다."""
    inf = float('inf')
    if (set(before) != set(after) or inf not in after or len(after) < 2
            or any(after[bound] < before[bound] for bound in after)):
        return '버킷이 온전하지 않음'
    added = [after[bound] - before[bound] for bound in sorted(after)]
    allowed = added[-1] * MAX_BUCKET_REVERSAL_RATIO
    if any(lower - upper > allowed for lower, upper in zip(added, added[1:])):
        return '버킷이 온전하지 않음'
    return None if added[-1] > 0 else '늘어난 것이 없음'


def added_percentile_ms(before, after, ratio):
    """두 시각 사이에 늘어난 만큼의 백분위(ms). Prometheus의 histogram_quantile처럼 구간 안을 직선으로 보고,
    마지막(+Inf) 구간이면 가장 큰 유한 경계를 쓴다. bucket_reason이 있으면 None이다."""
    if bucket_reason(before, after):
        return None
    added = sorted((bound, count - before[bound]) for bound, count in after.items())
    rank = ratio * added[-1][1]
    lower, below = 0.0, 0.0
    for bound, count in added:
        if count >= rank:
            if bound == float('inf'):
                break
            return (lower + (bound - lower) * (rank - below) / (count - below)) * 1000
        lower, below = bound, count
    return lower * 1000


def require_reserved(seen, reserved):
    """앱이 매장 몫을 실제로 받았는지 부하 전에 본다. seen은 {결제사: 온라인의 남은 자리}다."""
    expected = TOTAL_CONCURRENT - reserved
    if any(seen.get(provider) != expected for provider in ('A', 'B')):
        raise SystemExit(f'매장 몫 {reserved}이 적용되지 않았습니다. 온라인의 남은 자리가 {expected}이어야 하는데 {seen}입니다')


def scrape():
    url = f'http://127.0.0.1:{environment.MANAGEMENT_PORT}/actuator/prometheus'
    with urllib.request.urlopen(url, timeout=30) as response:
        return response.read().decode()


def read_window(load, warm, seconds):
    """본 구간의 첫 요청과 그로부터 seconds가 지난 때에 획득 시간 버킷을 읽는다.
    (첫 요청 시각, 읽은 두 시각, 앞 버킷, 뒤 버킷, 못 쓰는 까닭)을 돌려준다.
    늦었거나 읽지 못한 버킷은 None이고, 까닭은 먼저 생긴 것이다."""
    deadline = time.monotonic() + warm + MARK_SLACK_SECONDS
    while True:
        main_start = load.main_started()
        if main_start is not None:
            break
        if load.process.poll() is not None or time.monotonic() >= deadline:
            return None, None, None, None, '표시를 못 봄'
        time.sleep(0.1)
    window, found, reason = [], [], None
    for due in (main_start, main_start + seconds):
        time.sleep(max(0.0, due - time.time()))
        try:
            text, failed = scrape(), None
        except OSError:
            text, failed = None, '수집 실패'
        read_at = time.time()
        window.append(read_at)
        if not failed and read_at - due > MAX_LATE_SECONDS:
            failed = '늦게 읽음'
        found.append(None if failed else buckets(text, ACQUIRE))
        reason = reason or failed
    return main_start, window, found[0], found[1], reason


def pending_max(start, seconds):
    """본 구간에 수집한 커넥션 대기 수의 최댓값. 15초 표본이라 참고로만 쓴다."""
    try:
        return measure.maximum(measure.instant(environment.PROMETHEUS_URL, f'{PENDING}[{seconds}s]',
                                               at=start + seconds))
    except OSError:
        return None


def channel_load(summary, prefix):
    """한 채널의 값. 버려진 요청 수는 두 채널의 합이라 여기 넣지 않는다."""
    values = measure.load_summary(summary, prefix)
    del values['dropped']
    return values


def run(args, app, proxy):
    require_reserved(gauges(scrape(), ONLINE_GAUGE, 'provider'), args.reserved)
    # 지연은 기본값(100ms)과 다를 때만 넘긴다. 기본값은 Load가 갖고 있다
    delay = {} if args.delay == 100 else {'delay': args.delay}
    with environment.Load(args.label, args.online, args.seconds, args.warm, pos_rate=args.pos, mark=True,
                          **delay) as load:
        main_start, window, before, after, acquire_reason = read_window(load, args.warm, args.seconds)
        load.wait(args.warm + args.seconds + 120)
    summary = load.summary()
    combined = {'online': channel_load(summary, ''), 'pos': channel_load(summary, 'pos_') if args.pos else None,
                'dropped': measure.load_summary(summary)['dropped'], 'k6_exit_code': load.process.returncode,
                'interrupted': load.interrupted}
    # 남은 복구가 상태를 바꾸기 전, 부하가 끝난 직후에 센다
    rows = [(channel, status, int(attempts), int(limited), int(count))
            for channel, status, attempts, limited, count in environment.sql(PAYMENTS_SQL)]
    rejected = [(channel, provider, int(count)) for channel, provider, count in environment.sql(REJECTED_SQL)]
    started = {name: combined[key]['started'] for name, key in (('ONLINE', 'online'), ('POS', 'pos'))
               if combined[key] is not None}
    failures = limit_failures(rows, rejected, started)
    reason = problem(combined, {name: found['failed'] for name, found in failures.items()})
    verdict = {'valid': reason is None, 'passed': reason is None, 'invalid_reason': reason}
    acquire_reason = acquire_reason or bucket_reason(before, after)
    extra = {'load': combined, 'limit_failures': failures,
             'connection_acquire_p95_ms': None if acquire_reason else added_percentile_ms(before, after, 0.95),
             'connection_acquire_reason': acquire_reason,
             'connection_pending_max': None if main_start is None else pending_max(main_start, args.seconds),
             'connection_window': window, 'reserved': args.reserved}
    return extra, verdict, None

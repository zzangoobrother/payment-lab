"""Docker 없이 도는 단위 테스트. ProxyTest만 Java 21로 Proxy.java를 띄운다."""
import contextlib
import http.client
import http.server
import io
import json
import pathlib
import socket
import threading
import time
import unittest
from unittest import mock

import audit
import bench
import environment
import faults
import measure

REPO = pathlib.Path(__file__).resolve().parents[2]


class RecoveryTest(unittest.TestCase):
    # 시도: (id, 확정 시각 또는 None), 기록: {id: (상태, 기록 시각)}. 시각은 초
    def test_clock_starts_at_the_later_of_release_and_record(self):
        result = measure.judge(released=100.0, attempts=[(1, 130.0), (2, 170.0)],
                               records={1: ('APPROVED', 50.0), 2: ('DECLINED', 120.0)}, minimum=1)
        self.assertEqual(result['seconds'], [30.0, 50.0])
        self.assertEqual((result['with_result'], result['within_60']), (2, 2))

    def test_not_processed_and_missing_are_counted_apart(self):
        result = measure.judge(released=0.0, attempts=[(1, 10.0), (2, 400.0), (3, 410.0)],
                               records={1: ('APPROVED', -5.0), 2: ('NOT_PROCESSED', 399.0)}, minimum=1)
        self.assertEqual((result['with_result'], result['without_result']), (1, 2))
        self.assertEqual(result['ratio'], 1.0)

    def test_unresolved_with_result_is_a_failure(self):
        result = measure.judge(released=0.0, attempts=[(1, None), (2, 5.0)],
                               records={1: ('APPROVED', 0.0), 2: ('APPROVED', 0.0)}, minimum=1)
        self.assertEqual((result['ratio'], result['unresolved']), (0.5, 1))
        self.assertFalse(result['passed'])

    def test_sample_rules_differ_by_measurement(self):
        one = dict(released=0.0, attempts=[(1, 1.0)], records={1: ('APPROVED', 0.0)})
        self.assertFalse(measure.judge(**one, minimum=20)['valid'])          # recover
        self.assertTrue(measure.judge(**one, exactly=1)['valid'])            # single
        self.assertFalse(measure.judge(**one, exactly=400)['valid'])         # backlog
        few = measure.judge(**one, minimum=20, count_only_below_minimum=True)  # slow
        self.assertTrue(few['valid'])
        self.assertIsNone(few['ratio'])
        self.assertIsNone(few['passed'])

    def test_restart_without_leftovers_is_invalid(self):
        self.assertFalse(measure.restart_verdict(leftover=0, unresolved=0)['valid'])
        self.assertTrue(measure.restart_verdict(leftover=3, unresolved=0)['passed'])
        self.assertFalse(measure.restart_verdict(leftover=3, unresolved=1)['passed'])

    def test_cohort_is_what_was_unresolved_at_release(self):
        # (id, 생성, 상태, updated_at). 해제 시각은 100
        rows = [(1, 90.0, 'UNKNOWN', 95.0),      # 아직 미확정
                (2, 90.0, 'SUCCEEDED', 100.0),   # 해제 순간에 확정
                (3, 99.9, 'SUCCEEDED', 101.0),   # 해제 직전에 생김
                (4, 90.0, 'SUCCEEDED', 99.0),    # 해제 전에 이미 확정
                (5, 100.0, 'UNKNOWN', 100.5)]    # 해제 뒤에 생김
        self.assertEqual(measure.cohort(rows, released=100.0), [1, 2, 3])

    def test_no_record_attempts_must_wait_for_the_window(self):
        # (id, 생성, 확정, 상태, 사유). 유효 기한은 300초
        ok = (1, 0.0, 301.0, 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED')
        early = (2, 0.0, 299.0, 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED')
        approved = (3, 0.0, 301.0, 'SUCCEEDED', None)
        self.assertEqual(measure.window_violations([ok, early, approved]), [2, 3])

    def test_exactly_sixty_seconds_is_within(self):
        result = measure.judge(0.0, [(1, 60.0), (2, 60.001)],
                               {1: ('APPROVED', 0.0), 2: ('APPROVED', 0.0)}, minimum=1)
        self.assertEqual(result['within_60'], 1)


class LoadTest(unittest.TestCase):
    def test_dropped_iterations_make_the_run_invalid(self):
        self.assertFalse(measure.load_verdict(dropped=1, responses={'201:PAID': 10}, p95=100.0)['valid'])

    def test_other_responses_fail_the_target(self):
        verdict = measure.load_verdict(dropped=0, responses={'201:PAID': 10, '503:NONE': 1}, p95=100.0)
        self.assertTrue(verdict['valid'])
        self.assertFalse(verdict['passed'])

    def test_slow_p95_fails_the_target(self):
        self.assertTrue(measure.load_verdict(0, {'201:PAID': 1}, 500.0)['passed'])
        self.assertFalse(measure.load_verdict(0, {'201:PAID': 1}, 500.1)['passed'])
        self.assertFalse(measure.load_verdict(0, {}, None)['passed'])

    def test_k6_summary_is_reduced_to_counts_and_percentiles(self):
        summary = {'metrics': {
            'resp_201_PAID': {'values': {'count': 7}},
            'resp_202_CANCELING': {'values': {'count': 1}},
            'resp_503_NONE': {'values': {'count': 0}},
            'paid_ms': {'values': {'p(50)': 1.0, 'p(95)': 2.0, 'p(99)': 3.0, 'max': 4.0}},
        }}
        self.assertEqual(measure.load_summary(summary),
                         {'dropped': 0, 'responses': {'201:PAID': 7, '202:CANCELING': 1},
                          'p50': 1.0, 'p95': 2.0, 'p99': 3.0, 'max': 4.0})


class AlertTest(unittest.TestCase):
    def test_expressions_are_copied_from_the_rules_file(self):
        rules = (REPO / 'monitoring/prometheus/rules/payment-lab.rules.yml').read_text()
        flat = ''.join(rules.split())
        self.assertEqual(8, len(measure.ALERT_EXPRESSIONS))
        for name, expression in measure.ALERT_EXPRESSIONS.items():
            self.assertIn(''.join(expression.split()), flat, name)

    def test_alert_states_become_intervals(self):
        series = [{'metric': {'alertname': 'CircuitOpened', 'alertstate': 'firing', 'provider': 'A'},
                   'values': [[15, '1'], [30, '1'], [90, '1']]}]
        self.assertEqual(measure.alert_intervals(series, step=15),
                         [{'labels': {'alertname': 'CircuitOpened', 'alertstate': 'firing', 'provider': 'A'},
                           'intervals': [[15, 30], [90, 90]]}])

    def test_ratio_maximum_counts_only_enough_calls(self):
        ratio = [{'metric': {'provider': 'A'}, 'values': [[15, '1'], [30, '0.3'], [45, 'NaN']]}]
        calls = [{'metric': {'provider': 'A'}, 'values': [[15, '3'], [30, '20'], [45, '0']]}]
        self.assertEqual(1.0, measure.maximum(ratio))
        self.assertEqual(0.3, measure.maximum(measure.where_at_least(ratio, calls, 20)))
        self.assertIsNone(measure.maximum([]))

    def test_circuit_transitions_are_read_from_the_app_log(self):
        log = ('2026-12-27T13:00:00.500+09:00  WARN 1 --- [x] c.p.g.r.ProviderCircuits : '
               '회로 상태 전이 provider=A from=CLOSED to=OPEN\n'
               '2026-12-27T13:00:01.000+09:00  INFO 1 --- [x] other : 무관\n')
        self.assertEqual(measure.circuit_transitions(log),
                         [{'at': 1798344000.5, 'provider': 'A', 'from': 'CLOSED', 'to': 'OPEN'}])

    def test_pull_time_is_the_first_pull_log(self):
        line = ('2026-12-27T13:00:0{}.000+09:00  INFO 1 --- [x] p : '
                '밀린 복구 조회를 앞당겼습니다: provider=A, count=100\n')
        self.assertEqual(1798344002.0, measure.pulled_at(line.format(2) + line.format(5)))
        self.assertIsNone(measure.pulled_at('2026-12-27T13:00:00.000+09:00 무관\n'))


class AuditTest(unittest.TestCase):
    def test_any_offending_row_fails_the_audit(self):
        with mock.patch.object(environment, 'sql', return_value=[]):
            self.assertTrue(audit.run()['passed'])

        def rows(text, db='payment_lab'):
            return [['7']] if "status IN ('SENDING'" in text else []

        with mock.patch.object(environment, 'sql', side_effect=rows):
            result = audit.run()
        self.assertFalse(result['passed'])
        self.assertEqual({'남은 미확정 시도': ['7']}, result['failures'])

    def test_audit_command_exits_with_one_on_failure(self):
        failed = {'passed': False, 'failures': {'금액이나 거래 ID가 다름': ['3']}, 'parked': 0}
        out = io.StringIO()
        with mock.patch.object(audit, 'run', return_value=failed), \
                mock.patch.object(environment, 'lock'), contextlib.redirect_stdout(out):
            self.assertEqual(1, bench.main(['audit']))
        self.assertIn('3', out.getvalue())

    def test_audit_takes_no_jar_or_label(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            bench.parser().parse_args(['audit', '--jar', 'x.jar'])


class BacklogTest(unittest.TestCase):
    """개선 전 jar로는 돌릴 수 없는 backlog 명령의 구간 계산."""

    def run_backlog(self, log):
        app = mock.Mock()
        app.start.return_value = 1798344000.0          # 2026-12-27T13:00:00+09:00
        app.log.read_text.return_value = log
        found = {1: (0.0, 1798344010.0, 'SUCCEEDED', None), 2: (0.0, 1798344045.0, 'SUCCEEDED', None)}
        with mock.patch.object(bench, 'insert_backlog') as insert, \
                mock.patch.object(bench, 'judged', return_value={}), \
                mock.patch.object(faults, 'states', return_value=found), \
                mock.patch.object(faults, 'drain', return_value=True):
            extra, verdict = bench.backlog(mock.Mock(rows=2), app, None)
        insert.assert_called_once_with(2)
        return verdict

    def test_thirty_seconds_are_counted_from_the_pull(self):
        verdict = self.run_backlog('2026-12-27T13:00:20.000+09:00 INFO 밀린 복구 조회를 앞당겼습니다: '
                                   'provider=A, count=2\n')
        self.assertEqual((20.0, 25.0, True), (verdict['ready_to_pull_seconds'], verdict['pull_to_done_seconds'],
                                              verdict['within_30_after_pull']))

    def test_without_a_pull_log_the_target_is_not_met(self):
        verdict = self.run_backlog('')
        self.assertIsNone(verdict['pull_to_done_seconds'])
        self.assertFalse(verdict['within_30_after_pull'])


class ClockTest(unittest.TestCase):
    def test_skew_over_one_second_is_rejected(self):
        with self.assertRaises(SystemExit):
            environment.require_clock_skew(1.2)
        with self.assertRaises(SystemExit):
            environment.require_clock_skew(-1.2)
        environment.require_clock_skew(0.9)


class FaultTest(unittest.TestCase):
    def test_paused_provider_is_released_even_when_the_measurement_fails(self):
        calls = []
        with mock.patch.object(environment, 'compose', side_effect=lambda *a, **k: calls.append(a[0])):
            with self.assertRaises(RuntimeError), faults.fault('paused', None) as release:
                raise RuntimeError('도중 실패')
            self.assertEqual(['pause', 'unpause'], calls)
            with faults.fault('paused', None) as release:
                release()
        # 이미 풀었으면 다시 풀지 않는다
        self.assertEqual(['pause', 'unpause'] * 2, calls)


class ProxyTest(unittest.TestCase):
    """Proxy.java를 가짜 결제사 앞에 띄운다. java 21이 필요하다."""
    SLOW_MILLIS = 100

    @classmethod
    def setUpClass(cls):
        cls.received = []

        class Provider(http.server.BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'
            disable_nagle_algorithm = True

            def do_POST(self):
                body = self.rfile.read(int(self.headers['Content-Length']))
                cls.received.append(body)
                self.send_response(410)
                self.send_header('Content-Type', 'application/problem+json')
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        cls.provider = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Provider)
        cls.provider.daemon_threads = True
        threading.Thread(target=cls.provider.serve_forever, daemon=True).start()
        cls.proxy = faults.Proxy(0, f'http://127.0.0.1:{cls.provider.server_port}', cls.SLOW_MILLIS)
        cls.proxy.__enter__()

    @classmethod
    def tearDownClass(cls):
        cls.proxy.__exit__(None, None, None)
        cls.provider.shutdown()
        cls.provider.server_close()

    def connect(self, timeout=5):
        connection = http.client.HTTPConnection('127.0.0.1', self.proxy.port, timeout=timeout)
        self.addCleanup(connection.close)
        return connection

    def post(self, connection, body=b'{"a":1}'):
        connection.request('POST', '/v1/authorizations', body, {'Content-Type': 'application/json'})

    def test_pass_keeps_status_body_and_content_type(self):
        self.proxy.mode('pass')
        connection = self.connect()
        self.post(connection)
        response = connection.getresponse()
        self.assertEqual((410, b'{"a":1}', 'application/problem+json'),
                         (response.status, response.read(), response.headers['Content-Type']))

    def test_drop_delivers_but_never_answers(self):
        before = time.time()
        at = self.proxy.mode('drop')
        self.assertTrue(before - 0.1 <= at <= time.time() + 0.1)
        count = len(self.received)
        dropped = self.connect(timeout=1)
        self.post(dropped)
        with self.assertRaises(socket.timeout):
            dropped.getresponse()
        self.assertEqual(count + 1, len(self.received))
        self.proxy.mode('pass')
        fresh = self.connect()
        self.post(fresh)
        self.assertEqual(410, fresh.getresponse().status)
        # drop 때 들어온 요청은 모드를 바꿔도 답하지 않는다
        dropped.sock.settimeout(0.5)
        with self.assertRaises(socket.timeout):
            dropped.sock.recv(1)

    def test_slow_is_decided_per_request(self):
        self.proxy.mode('slow')
        before = self.proxy.stats()['slow']
        connection = self.connect()
        slow = 0
        for _ in range(200):
            started = time.monotonic()
            self.post(connection)
            connection.getresponse().read()
            slow += time.monotonic() - started >= self.SLOW_MILLIS / 1000
        after = self.proxy.stats()['slow']
        delayed = after['delayed'] - before['delayed']
        self.assertEqual(200, after['requests'] - before['requests'])
        self.assertTrue(0.1 <= delayed / 200 <= 0.3, delayed)
        self.assertGreaterEqual(slow, delayed)


if __name__ == '__main__':
    unittest.main()

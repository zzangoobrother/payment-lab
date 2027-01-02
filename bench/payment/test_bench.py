"""Docker 없이 도는 단위 테스트. ProxyTest만 Java 21로 Proxy.java를 띄운다."""
import contextlib
import http.client
import http.server
import io
import json
import os
import pathlib
import re
import socket
import sqlite3
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

import audit
import bench
import cancel_kill
import channel
import environment
import faults
import measure
import order_outbox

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
            'started': {'values': {'count': 9}},
        }}
        self.assertEqual(measure.load_summary(summary),
                         {'dropped': 0, 'started': 9, 'responses': {'201:PAID': 7, '202:CANCELING': 1},
                          'p50': 1.0, 'p95': 2.0, 'p99': 3.0, 'max': 4.0})


class AlertTest(unittest.TestCase):
    def test_expressions_are_copied_from_the_rules_file(self):
        rules = (REPO / 'monitoring/prometheus/rules/payment-lab.rules.yml').read_text()
        flat = ''.join(rules.split())
        self.assertEqual(8, len(measure.ALERT_EXPRESSIONS))
        for name, expression in measure.ALERT_EXPRESSIONS.items():
            self.assertIn(''.join(expression.split()), flat, name)

    def test_the_six_alerts_of_the_normal_load(self):
        self.assertEqual({'RecoveryStuck', 'RecoveryClaimFailing', 'CircuitOpened', 'AuthorizationFailureRatioHigh',
                          'PaymentApiSlow', 'ConnectionPoolExhausted'}, set(measure.NORMAL_LOAD_ALERTS))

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
    def run_audit(self, ledger, approved, unresolved=(), other_leg=()):
        def rows(text, db='payment_lab'):
            if text == audit.LEDGER_COUNT:
                return [[str(ledger)]]
            if text == audit.APPROVED_COUNT:
                return [[str(approved)]]
            if "status IN ('SENDING'" in text:
                return [[str(i)] for i in unresolved]
            if 'e.leg_id <> a.leg_id' in text:
                return [[str(i)] for i in other_leg]
            return []

        with mock.patch.object(environment, 'sql', side_effect=rows):
            return audit.run()

    def test_any_offending_row_fails_the_audit(self):
        self.assertTrue(self.run_audit(3, 3)['passed'])
        result = self.run_audit(3, 3, unresolved=[7])
        self.assertFalse(result['passed'])
        self.assertEqual({'남은 미확정 시도': ['7']}, result['failures'])

    def test_a_ledger_pointing_at_another_legs_attempt_fails_the_audit(self):
        result = self.run_audit(3, 3, other_leg=[1, 2])
        self.assertFalse(result['passed'])
        self.assertEqual({'원장과 시도의 leg가 다름(payment_entry id)': ['1', '2']}, result['failures'])

    def test_nothing_to_compare_is_a_failure(self):
        result = self.run_audit(0, 0)
        self.assertFalse(result['passed'])
        self.assertEqual({'ledger': 0, 'approved': 0}, result['counts'])
        self.assertEqual({'ledger': 2, 'approved': 2}, self.run_audit(2, 2)['counts'])

    def test_audit_command_exits_with_one_on_failure(self):
        failed = {'passed': False, 'failures': {'금액이나 거래 ID가 다름': ['3']}, 'parked': 0,
                  'counts': {'ledger': 1, 'approved': 1}}
        out = io.StringIO()
        with mock.patch.object(audit, 'run', return_value=failed), \
                mock.patch.object(environment, 'lock'), contextlib.redirect_stdout(out):
            self.assertEqual(1, bench.main(['audit']))
        self.assertIn('3', out.getvalue())

    def test_audit_takes_no_jar_or_label(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            bench.parser().parse_args(['audit', '--jar', 'x.jar'])


class BacklogTest(unittest.TestCase):
    """개선 전 jar로는 돌릴 수 없는 backlog 명령의 판정."""

    def judge(self, ready_to_pull, pull_to_done, resolved=400, log=True, valid=True):
        ready = 1000.0
        pulled = ready + ready_to_pull if log else None
        done = [ready + ready_to_pull + pull_to_done] * resolved + [None] * (400 - resolved)
        judged = {'valid': valid, 'passed': True}
        return measure.backlog_verdict(judged, ready, pulled, done)

    def test_thirty_seconds_are_counted_from_the_pull(self):
        late = self.judge(10.0, 45.0)
        self.assertEqual((True, False), (late['valid'], late['passed']))
        early = self.judge(40.0, 25.0)
        self.assertEqual((True, True, 40.0, 25.0), (early['valid'], early['passed'],
                                                     early['ready_to_pull_seconds'], early['pull_to_done_seconds']))
        self.assertTrue(self.judge(10.0, 30.0)['passed'])

    def test_the_limit_is_compared_before_rounding(self):
        for took, passed in ((29.9996, True), (30.0, True), (30.0004, False)):
            self.assertEqual(passed, self.judge(10.0, took)['passed'], took)
        self.assertEqual(30.0, self.judge(10.0, 30.0004)['pull_to_done_seconds'])

    def test_without_a_pull_log_it_is_invalid(self):
        verdict = self.judge(0.0, 1.0, log=False)
        self.assertEqual((False, False), (verdict['valid'], verdict['passed']))
        self.assertIn('앞당', verdict['invalid_reason'])

    def test_every_row_must_be_resolved(self):
        verdict = self.judge(10.0, 5.0, resolved=399)
        self.assertEqual((False, 399), (verdict['passed'], verdict['resolved']))
        self.assertFalse(self.judge(10.0, 5.0, valid=False)['passed'])

    def test_command_uses_the_pull_log_and_reports_the_downtime(self):
        app = mock.Mock()
        app.start.return_value = 1798344000.0          # 2026-12-27T13:00:00+09:00
        app.log.read_text.return_value = ('2026-12-27T13:00:20.000+09:00 INFO 밀린 복구 조회를 앞당겼습니다: '
                                          'provider=A, count=2\n')
        found = {1: (0.0, 1798344010.0, 'SUCCEEDED', None), 2: (0.0, 1798344045.0, 'SUCCEEDED', None)}
        with mock.patch.object(bench, 'insert_backlog') as insert, \
                mock.patch.object(bench, 'judged', return_value={'valid': True, 'passed': True}), \
                mock.patch.object(faults, 'wait_resolved', return_value=found):
            extra, verdict, window = bench.backlog(mock.Mock(rows=2), app, None)
        insert.assert_called_once_with(2)
        self.assertEqual((25.0, True, None), (verdict['pull_to_done_seconds'], verdict['passed'], window))
        self.assertEqual(1798344000.0, extra['app_down'][1])

    def test_a_resolution_after_the_limit_is_not_counted(self):
        ready = 1798344000.0                           # 2026-12-27T13:00:00+09:00
        app = mock.Mock()
        app.start.return_value = ready
        # 상한 10초 전에야 앞당겼고, 한 건은 상한 5초 뒤에 확정됐다. 앞당긴 때부터는 15초다
        app.log.read_text.return_value = ('2026-12-27T13:09:50.000+09:00 INFO 밀린 복구 조회를 앞당겼습니다: '
                                          'provider=A, count=2\n')
        found = {1: (0.0, ready + 595.0, 'SUCCEEDED', None), 2: (0.0, ready + 605.0, 'SUCCEEDED', None)}
        records = {1: ('APPROVED', ready), 2: ('APPROVED', ready)}
        with mock.patch.object(bench, 'insert_backlog'), \
                mock.patch.object(faults, 'states', return_value=found), \
                mock.patch.object(faults, 'records', return_value=records), \
                mock.patch.object(faults.time, 'time', return_value=ready + 606.0), \
                mock.patch.object(faults.time, 'sleep'):
            _, verdict, _ = bench.backlog(mock.Mock(rows=2), app, None)
        self.assertEqual((1, 1, None, False), (verdict['resolved'], verdict['unresolved'],
                                               verdict['pull_to_done_seconds'], verdict['passed']))


class NotSentTest(unittest.TestCase):
    """결제사에 보내지 않은 거래는 분모에도 기한 위반에도 넣지 않는다."""

    def test_never_sent_attempts_are_counted_apart(self):
        result = measure.judge(0.0, [(1, 5.0), (2, 1.0), (3, 2.0)], {1: ('APPROVED', 0.0)}, minimum=1,
                               not_sent={2, 3})
        self.assertEqual((1, 0, 2, 1.0), (result['with_result'], result['without_result'], result['not_sent'],
                                          result['ratio']))

    def test_never_sent_attempts_do_not_violate_the_window(self):
        rows = [(i, 0.0, 1.0, 'NOT_SENT', reason)
                for i, reason in enumerate(('CIRCUIT_OPEN', 'BULKHEAD_FULL', 'CONNECT_FAILED'))]
        self.assertEqual([], measure.window_violations(rows))
        self.assertEqual([9], measure.window_violations([(9, 0.0, 1.0, 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED')]))
        self.assertTrue(measure.never_sent('NOT_SENT', 'CIRCUIT_OPEN'))
        self.assertFalse(measure.never_sent('NOT_SENT', 'CONFIRMED_NOT_PROCESSED'))

    def test_the_command_passes_them_to_the_judgement(self):
        found = {1: (0.0, 5.0, 'SUCCEEDED', None), 2: (0.0, 1.0, 'NOT_SENT', 'CIRCUIT_OPEN')}
        with mock.patch.object(faults, 'wait_resolved', return_value=found), \
                mock.patch.object(faults, 'records', return_value={1: ('APPROVED', 0.0)}), \
                mock.patch.object(faults, 'states', return_value=found):
            verdict = bench.judged([1, 2], 0.0, 0.0, minimum=1)
            bench.check_window([1, 2], verdict)
        self.assertEqual((1, 1, [], []), (verdict['not_sent'], verdict['not_sent_after_drain'],
                                          verdict['window_violations'],
                                          verdict['without_result_seconds_after_drain']))

    def test_values_frozen_at_judgement_are_not_rewritten_after_the_drain(self):
        frozen = {'passed': True, 'not_sent': 0, 'without_result': 1}
        verdict = dict(frozen)
        found = {1: (0.0, 1.0, 'NOT_SENT', 'CIRCUIT_OPEN')}
        with mock.patch.object(faults, 'records', return_value={}), \
                mock.patch.object(faults, 'states', return_value=found):
            bench.check_window([1], verdict)
        self.assertEqual(frozen, {key: verdict[key] for key in frozen})
        self.assertEqual((1, []), (verdict['not_sent_after_drain'], verdict['without_result_seconds_after_drain']))


class FaultAppliedTest(unittest.TestCase):
    """장애가 실제로 걸리지 않았으면 측정은 무효다."""
    LOAD = {'dropped': 0, 'started': 1, 'responses': {'201:PAID': 1}, 'k6_exit_code': 0, 'interrupted': False}

    def run_command(self, command, stats, summary=None, **args):
        proxy = mock.Mock()
        proxy.stats.return_value = stats
        load = mock.MagicMock()
        load.__enter__.return_value = load
        load.result.return_value = summary or self.LOAD
        load.unknown_payments.return_value = []

        @contextlib.contextmanager
        def fault(kind, proxy):
            yield lambda: (0.0, 0.0)

        with mock.patch.object(environment, 'Load', return_value=load), \
                mock.patch.object(faults, 'fault', fault), \
                mock.patch.object(faults, 'wait_older_transactions'), \
                mock.patch.object(faults, 'pick', return_value=[]), \
                mock.patch.object(faults, 'attempts_of_payments', return_value=[]), \
                mock.patch.object(bench, 'pay', return_value=(202, 'UNKNOWN')), \
                mock.patch.object(bench, 'judged', return_value={'valid': True, 'passed': True}), \
                mock.patch.object(bench.time, 'sleep'):
            _, verdict, _ = command(mock.Mock(label='unit', **args), None, proxy)
        return verdict

    def assert_applied(self, expected, verdict):
        self.assertEqual((expected, expected), (verdict['valid'], verdict['passed']))
        if not expected:
            self.assertIn('장애', verdict['invalid_reason'])

    def test_unfinished_requests_invalidate_only_the_normal_load(self):
        for started, expected in ((3, False), (1, True)):
            load = mock.MagicMock()
            load.__enter__.return_value = load
            load.result.return_value = {**self.LOAD, 'started': started, 'p95': 1.0}
            with mock.patch.object(environment, 'Load', return_value=load):
                # soak도 같은 함수를 쓴다
                extra, verdict, _ = bench.steady(mock.Mock(label='unit', rps=10, warm=0, seconds=1), None, None)
            self.assertEqual((expected, expected), (verdict['valid'], verdict['passed']), started)
            self.assertEqual(started, extra['load']['started'])
            if not expected:
                self.assertIn('2건', verdict['invalid_reason'])
        self.assertIs(bench.steady, bench.MEASUREMENTS['load'])
        self.assertIs(bench.steady, bench.MEASUREMENTS['soak'])
        # 장애 명령은 SIGINT로 부하를 끊으므로 처리 중인 요청이 남는 것이 정상이다
        summary = {**self.LOAD, 'started': 3, 'interrupted': True}
        verdict = self.run_command(bench.recover, {'drop': {'requests': 1}}, summary=summary, fault='lost',
                                   seconds=1, quiet=False)
        self.assert_applied(True, verdict)

    def test_unfinished_requests_invalidate_slow_but_not_a_run_that_cuts_the_load(self):
        summary = {**self.LOAD, 'started': 3}
        verdict = self.run_command(bench.slow, {'slow': {'requests': 100, 'delayed': 1}}, summary=summary)
        self.assertEqual((False, False), (verdict['valid'], verdict['passed']))
        self.assertIn('2건', verdict['invalid_reason'])
        # restart도 SIGINT로 부하를 끊는다
        app = mock.Mock()
        app.start.return_value = 0.0
        load = mock.MagicMock()
        load.__enter__.return_value = load
        load.result.return_value = {**summary, 'interrupted': True}
        with mock.patch.object(environment, 'Load', return_value=load), \
                mock.patch.object(environment, 'sql', return_value=[['1']]), \
                mock.patch.object(faults, 'wait_resolved', return_value={1: (0.0, 1.0, 'SUCCEEDED', None)}), \
                mock.patch.object(bench.time, 'sleep'):
            _, verdict, _ = bench.restart(mock.Mock(label='unit'), app, None)
        load.stop.assert_called_once_with()
        self.assertEqual((True, True), (verdict['valid'], verdict['passed']))

    def test_slow_without_a_delayed_request_is_invalid(self):
        for delayed, expected in ((0, False), (1, True)):
            stats = {'slow': {'requests': 100, 'delayed': delayed}}
            self.assert_applied(expected, self.run_command(bench.slow, stats))

    def test_lost_without_a_dropped_request_is_invalid(self):
        for dropped, expected in ((0, False), (1, True)):
            stats = {'drop': {'requests': dropped}}
            self.assert_applied(expected, self.run_command(bench.recover, stats, fault='lost', seconds=1,
                                                           quiet=False))
            self.assert_applied(expected, self.run_command(bench.single, stats, seconds=1))

    def test_paused_does_not_depend_on_the_proxy_drop_count(self):
        verdict = self.run_command(bench.recover, {'drop': {'requests': 0}}, fault='paused', seconds=1, quiet=False)
        self.assert_applied(True, verdict)


class WaitResolvedTest(unittest.TestCase):
    def test_a_resolution_after_the_deadline_is_not_counted(self):
        first = {1: (0.0, 99.0, 'SUCCEEDED', None), 2: (0.0, None, 'UNKNOWN', None),
                 3: (0.0, None, 'UNKNOWN', None)}
        # 1초 잠든 사이에 하나는 상한에, 하나는 상한 뒤에 확정됐다
        second = {1: (0.0, 99.0, 'SUCCEEDED', None), 2: (0.0, 100.0, 'SUCCEEDED', None),
                  3: (0.0, 100.5, 'SUCCEEDED', None)}
        with mock.patch.object(faults, 'states', side_effect=[first, second]), \
                mock.patch.object(faults.time, 'time', return_value=99.5), \
                mock.patch.object(faults.time, 'sleep'):
            found = faults.wait_resolved([1, 2, 3], 100.0)
        self.assertEqual([99.0, 100.0, None], [found[i][1] for i in (1, 2, 3)])
        self.assertEqual((0.0, None, 'SUCCEEDED', None), found[3])

    def test_a_query_that_started_before_the_deadline_is_not_the_last(self):
        clock = [99.5]
        snapshots = [{1: (0.0, None, 'UNKNOWN', None), 2: (0.0, None, 'UNKNOWN', None)},
                     {1: (0.0, 99.9, 'SUCCEEDED', None), 2: (0.0, None, 'UNKNOWN', None)}]

        def states(ids):
            # 첫 조회는 상한 전에 시작해 상한 뒤에 끝난다. 세 번째 조회가 있으면 pop이 실패한다
            clock[0] = 100.2
            return snapshots.pop(0)

        with mock.patch.object(faults, 'states', side_effect=states), \
                mock.patch.object(faults.time, 'time', side_effect=lambda: clock[0]), \
                mock.patch.object(faults.time, 'sleep'):
            found = faults.wait_resolved([1, 2], 100.0)
        self.assertEqual([99.9, None], [found[i][1] for i in (1, 2)])


class ProviderSqlTest(unittest.TestCase):
    def queries(self, call):
        seen = []
        with mock.patch.object(environment, 'sql', side_effect=lambda text, db='payment_lab': seen.append(text) or []):
            call()
        return seen

    def test_records_are_matched_in_both_providers(self):
        query, = self.queries(lambda: faults.records([1]))
        for part in ("'A' AS provider", "SELECT 'B'", 'mockpg.mock_authorization', 'mockpg_b.mock_authorization',
                     'm.provider = a.provider COLLATE utf8mb4_0900_bin', 'm.request_id = a.merchant_request_id'):
            self.assertIn(part, query)

    def test_provider_comparisons_are_bytewise(self):
        texts = [*self.queries(lambda: faults.pick(1.0)), *self.queries(lambda: faults.attempts_of_payments([1])),
                 *audit.CHECKS.values()]
        compared = [text for text in texts if 'a.provider' in text or 'provider =' in text]
        self.assertGreaterEqual(len(compared), 5)
        for text in compared:
            if "provider = 'A'" in text:
                self.assertIn("provider COLLATE utf8mb4_0900_bin = 'A'", text)
            if 'm.provider' in text and 'ON ' in text:
                self.assertIn('COLLATE utf8mb4_0900_bin', text)


class VerdictTest(unittest.TestCase):
    def test_unresolved_leftovers_hide_the_percentiles(self):
        records = {1: ('APPROVED', 0.0), 2: ('APPROVED', 0.0)}
        result = measure.judge(0.0, [(1, 5.0), (2, None)], records, minimum=1)
        self.assertEqual((None, None, 5.0, 5.0), (result['p95'], result['max'], result['resolved_p95'],
                                                  result['resolved_max']))
        done = measure.judge(0.0, [(1, 5.0), (2, 7.0)], records, minimum=1)
        self.assertEqual((7.0, 7.0), (done['p95'], done['max']))

    def test_no_response_is_invalid(self):
        self.assertFalse(measure.load_verdict(0, {}, None)['valid'])

    def test_load_problems(self):
        ok = {'dropped': 0, 'responses': {'201:PAID': 1}, 'k6_exit_code': 0, 'interrupted': False}
        self.assertIsNone(measure.load_problem(ok))
        self.assertIsNone(measure.load_problem({**ok, 'k6_exit_code': 105, 'interrupted': True}))
        for broken in ({'dropped': 1}, {'responses': {}}, {'k6_exit_code': 107}):
            self.assertIsNotNone(measure.load_problem({**ok, **broken}), broken)

    def test_final_pass_needs_everything(self):
        good = ({'valid': True, 'passed': True}, {'passed': True}, True)
        self.assertTrue(measure.final_passed(*good))
        for index, bad in ((0, {'valid': False, 'passed': True}), (0, {'valid': True, 'passed': None}),
                           (1, {'passed': False}), (2, False)):
            args = list(good)
            args[index] = bad
            self.assertFalse(measure.final_passed(*args), bad)

    def test_scrape_coverage(self):
        samples = [(t, 1.0) for t in range(0, 150, 15)]
        self.assertEqual({'valid': True, 'reason': None, 'up_samples': 10, 'up_expected': 10},
                         measure.scrape_coverage(samples, 0, 150))
        missing = measure.scrape_coverage(samples[:8], 0, 150)
        self.assertEqual((False, 8, 10), (missing['valid'], missing['up_samples'], missing['up_expected']))
        failed = measure.scrape_coverage([(t, 0.0) for t, _ in samples], 0, 150)
        self.assertEqual((False, 0), (failed['valid'], failed['up_samples']))
        # 앱이 내려가 있던 60초는 기대 횟수에서 뺀다
        down = measure.scrape_coverage(samples[:2] + samples[6:], 0, 150, down=(30, 90))
        self.assertEqual((True, 6, 6), (down['valid'], down['up_samples'], down['up_expected']))

    def test_prometheus_must_see_the_app_before_the_load(self):
        with mock.patch.object(measure, 'instant', return_value=[{'value': [1, '0']}]), \
                self.assertRaises(SystemExit):
            environment.wait_scraped(timeout=0.1)
        with mock.patch.object(measure, 'instant', return_value=[{'value': [1, '1']}]):
            environment.wait_scraped(timeout=0.1)


class MeasurementTest(unittest.TestCase):
    """measurement()의 순서와 최종 합격. 바깥 세계는 모두 바꿔 끼운다."""

    def measure(self, command, verdict, up=10, drained=True, audited=True, alerts=(), extra_argv=()):
        calls = []

        def record(name, value=None):
            return lambda *args, **kwargs: calls.append(name) or value

        def scenario(args, app, proxy):
            calls.append('load')
            # 가짜 앱은 로그를 남기지 않는다
            (environment.WORK / 'unit.app.log').write_text('')
            return {}, dict(verdict), None

        argv = [command, '--jar', __file__, '--label', 'unit']
        if command == 'load':
            argv += ['--rps', '10']
        if command == 'recover':
            argv += ['--fault', 'lost', '--seconds', '10']
        if command == 'channel':
            argv += ['--online', '100', '--pos', '5', '--reserved', '4']
        argv += extra_argv
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            patches = [mock.patch.object(environment, name, side_effect=record(name, value)) for name, value in (
                ('require_k6', None), ('require_free_ports', None), ('require_free_disk', None),
                ('require_mocks', None), ('clock_skew', 0.0), ('reset_databases', None), ('fresh_prometheus', None),
                ('wait_scraped', None), ('seed_orders', None), ('seed_pos_orders', None), ('describe', {}), ('scalar', '0'))]
            app = mock.MagicMock()
            app.__enter__.return_value = app
            now = iter(range(0, 10_000_000, 150))
            patches += [
                # App과 Proxy는 만든 인자까지 calls에 남긴다
                mock.patch.object(environment, 'App',
                                  side_effect=lambda *args, **kwargs: calls.append(('App', args, kwargs)) or app),
                mock.patch.object(environment, 'WORK', tmp),
                mock.patch.object(bench, 'RESULTS', tmp),
                mock.patch.object(faults, 'Proxy', side_effect=lambda *args, **kwargs:
                                  calls.append(('Proxy', args, kwargs)) or mock.MagicMock()),
                mock.patch.object(faults, 'OverdueSampler', return_value=mock.MagicMock(**{
                    '__enter__.return_value.result.return_value': {},
                    '__exit__.side_effect': record('sampler_stopped', False)})),
                mock.patch.object(faults, 'drain', side_effect=record('drain', drained)),
                mock.patch.object(audit, 'run', side_effect=record('audit', {
                    'passed': audited, 'failures': {}, 'parked': 0, 'counts': {'ledger': 1, 'approved': 1}})),
                mock.patch.object(measure, 'alerts', return_value={'alerts': list(alerts), 'maxima': {}}),
                mock.patch.object(measure, 'up_samples', return_value=[(t * 15.0, 1.0) for t in range(up)]),
                mock.patch.object(bench.shutil, 'which', return_value=None),
                mock.patch.object(bench.time, 'sleep'),
                mock.patch.object(bench.time, 'time', side_effect=lambda: float(next(now))),
                mock.patch.dict(bench.MEASUREMENTS, {command: scenario}),
            ]
            with contextlib.ExitStack() as stack, contextlib.redirect_stdout(io.StringIO()):
                for patch in patches:
                    stack.enter_context(patch)
                code = bench.measurement(bench.parser().parse_args(argv))
            result = json.loads((tmp / 'unit.json').read_text())
        return code, result, calls

    def test_every_command_drains_before_the_audit(self):
        code, result, calls = self.measure('load', {'valid': True, 'passed': True})
        self.assertLess(calls.index('load'), calls.index('drain'))
        self.assertLess(calls.index('drain'), calls.index('audit'))
        self.assertLess(calls.index('require_mocks'), calls.index('reset_databases'))
        self.assertLess(calls.index('wait_scraped'), calls.index('load'))
        self.assertEqual((0, True, True), (code, result['passed'], result['drained']))

    def test_backlog_is_sampled_until_recovery_has_drained(self):
        _, _, calls = self.measure('load', {'valid': True, 'passed': True})
        self.assertLess(calls.index('drain'), calls.index('sampler_stopped'))

    def test_top_level_pass_follows_drain_audit_and_verdict(self):
        for options in ({'drained': False}, {'audited': False}):
            code, result, _ = self.measure('load', {'valid': True, 'passed': True}, **options)
            self.assertEqual((1, False), (code, result['passed']), options)
        code, result, _ = self.measure('load', {'valid': True, 'passed': False})
        self.assertEqual((1, False), (code, result['passed']))

    def test_missing_scrapes_invalidate_the_whole_normal_load_but_only_the_alerts_of_a_fault(self):
        # 시각이 150초씩 가는 가짜 시계라 up 표본이 1개면 모자란다
        for command in ('load', 'soak'):
            _, result, _ = self.measure(command, {'valid': True, 'passed': True}, up=1)
            self.assertEqual((False, False, False), (result['alerts']['valid'], result['verdict']['valid'],
                                                     result['passed']), command)
        _, result, _ = self.measure('recover', {'valid': True, 'passed': True}, up=1)
        self.assertEqual((False, True, True), (result['alerts']['valid'], result['verdict']['valid'],
                                               result['passed']))

    @staticmethod
    def alert(name, state):
        return {'labels': {'alertname': name, 'alertstate': state}, 'intervals': [[0.0, 15.0]]}

    def test_a_firing_alert_fails_the_normal_load(self):
        for command in ('load', 'soak'):
            code, result, _ = self.measure(command, {'valid': True, 'passed': True}, alerts=[
                self.alert('PaymentApiSlow', 'pending'), self.alert('PaymentApiSlow', 'firing'),
                self.alert('CircuitOpened', 'firing')])
            self.assertEqual((1, False, False), (code, result['passed'], result['verdict']['passed']), command)
            self.assertTrue(result['verdict']['valid'])
            self.assertEqual(['CircuitOpened', 'PaymentApiSlow'], result['verdict']['firing_alerts'])
            self.assertIn('CircuitOpened, PaymentApiSlow', result['verdict']['failed_reason'])

    def test_a_pending_alert_or_another_alert_does_not_fail_the_normal_load(self):
        for alert in (self.alert('PaymentApiSlow', 'pending'), self.alert('ScheduleDayStuck', 'firing')):
            code, result, _ = self.measure('load', {'valid': True, 'passed': True}, alerts=[alert])
            self.assertEqual((0, True), (code, result['passed']), alert)
            self.assertNotIn('failed_reason', result['verdict'])
            self.assertEqual([alert], result['alerts']['alerts'])

    def test_a_firing_alert_does_not_change_the_fault_verdict(self):
        code, result, _ = self.measure('recover', {'valid': True, 'passed': True},
                                       alerts=[self.alert('CircuitOpened', 'firing')])
        self.assertEqual((0, True), (code, result['passed']))
        self.assertNotIn('firing_alerts', result['verdict'])

    def test_a_firing_alert_does_not_fail_the_channel_run(self):
        code, result, _ = self.measure('channel', {'valid': True, 'passed': True},
                                       alerts=[self.alert('CircuitOpened', 'firing')])
        self.assertEqual((0, True), (code, result['passed']))
        self.assertNotIn('failed_reason', result['verdict'])

    def test_missing_scrapes_or_a_failed_audit_invalidate_the_channel_run(self):
        for options in ({'up': 1}, {'audited': False}, {'drained': False}):
            code, result, _ = self.measure('channel', {'valid': True, 'passed': True}, **options)
            self.assertEqual((1, False, False), (code, result['passed'], result['verdict']['valid']), options)

    def test_the_channel_run_bypasses_the_proxy_and_passes_the_reservation(self):
        _, _, calls = self.measure('channel', {'valid': True, 'passed': True})
        made = {call[0]: call for call in calls if isinstance(call, tuple)}
        self.assertNotIn('Proxy', made)
        _, args, kwargs = made['App']
        self.assertEqual(environment.MOCK_URL['A'], args[2])
        self.assertIn('--payment.gateway.resilience.pos-reserved-concurrent-calls=4',
                      [*args, *kwargs.values()][3])
        self.assertIn('seed_pos_orders', calls)

    def test_other_commands_start_the_app_without_the_channel_options(self):
        _, _, calls = self.measure('load', {'valid': True, 'passed': True})
        _, args, kwargs = next(call for call in calls if isinstance(call, tuple) and call[0] == 'App')
        self.assertEqual([], [*args, *kwargs.values()][3])
        self.assertNotIn('seed_pos_orders', calls)

    def test_the_channel_result_records_the_provider_delay(self):
        for extra_argv, delay in (((), 100), (('--delay', '300'), 300)):
            _, result, _ = self.measure('channel', {'valid': True, 'passed': True}, extra_argv=extra_argv)
            self.assertEqual(delay, result['delay_ms'], extra_argv)


class CancelKillTest(unittest.TestCase):
    """강제 종료 실험의 판정 함수."""

    CLEAN = {**{key: 0 for key in cancel_kill.CRITERIA}, 'in_progress_at_kill': 3,
             'expected_cancels': 900, 'compared_cancels': 900, 'compared_provider_cancels': 900,
             'unknown_delayed_cancels': 90,
             'app_returncode': -9}

    def test_next_action(self):
        cases = {(200, None): 'done', (202, None): 'same-key', (409, 'CANCEL_IN_PROGRESS'): 'same-key',
                 (503, 'PROVIDER_UNAVAILABLE'): 'same-key', (None, None): 'same-key',
                 (422, 'CANCEL_REJECTED'): 'new-key', (409, 'ITEM_ALREADY_CANCELED'): 'fail', (500, None): 'fail'}
        for (status, code), expected in cases.items():
            self.assertEqual(expected, cancel_kill.next_action(status, code), (status, code))

    def test_clean_counts_pass(self):
        self.assertEqual({'valid': True, 'passed': True, 'failed': []}, cancel_kill.verdict(self.CLEAN))

    def test_every_criterion_alone_fails_and_is_named(self):
        # 설계 6.2 기준 표의 항목과 클라이언트가 본 것
        expected = {'items_without_one_completed', 'payments_not_canceled', 'other_status_cancels',
                    'rejected_cancels', 'not_processed_with_effects', 'over_canceled', 'cancel_sum_mismatch',
                    'leg_canceled_amount_mismatch', 'cancel_record_mismatch', 'provider_record_mismatch',
                    'completed_without_one_restore', 'member_balance_changed', 'parked_tasks', 'unsettled',
                    'unfinished_items', 'unexpected_responses', 'missing_delays', 'completed_without_one_item',
                    'cancel_item_wrong_payment', 'cancel_entry_wrong_payment', 'cancel_attempt_wrong_payment',
                    'restore_wrong_member', 'restore_lot_wrong_payment', 'cancel_entry_wrong_attempt'}
        self.assertEqual(expected, set(cancel_kill.CRITERIA))
        for key, label in cancel_kill.CRITERIA.items():
            result = cancel_kill.verdict({**self.CLEAN, key: 1})
            self.assertEqual((True, False, [f'{label}: 1']), (result['valid'], result['passed'], result['failed']), key)

    def test_a_kill_without_cancels_in_progress_is_invalid(self):
        for value in (0, None):
            result = cancel_kill.verdict({**self.CLEAN, 'in_progress_at_kill': value})
            self.assertEqual((False, False), (result['valid'], result['passed']), value)
            self.assertIn('무효', result['failed'][0])

    def test_the_compared_counts_must_be_exactly_three_per_order(self):
        for key in cancel_kill.COMPARED:
            for value in (0, 300, 899, 901, None):
                result = cancel_kill.verdict({**self.CLEAN, key: value})
                self.assertFalse(result['passed'], (key, value))
                self.assertEqual([f'{cancel_kill.COMPARED[key]}: {value}건(기대 900)'], result['failed'])
        # 첫 요청이 세 품목을 모두 취소하고 나머지에도 200을 주면 완료 취소는 주문 수만큼이다
        whole = {**self.CLEAN, 'compared_cancels': 300, 'compared_provider_cancels': 300}
        self.assertFalse(cancel_kill.verdict(whole)['passed'])
        unknown = dict(self.CLEAN)
        del unknown['expected_cancels']
        self.assertFalse(cancel_kill.verdict(unknown)['passed'])

    def test_no_delayed_cancel_left_unknown_is_a_failure(self):
        result = cancel_kill.verdict({**self.CLEAN, 'unknown_delayed_cancels': 0})
        self.assertEqual([f"{cancel_kill.REQUIRED['unknown_delayed_cancels']}: 0건"], result['failed'])

    def test_every_item_has_a_card_share(self):
        # 배분 몫은 쿠폰·포인트 전체보다 클 수 없으므로 품목 금액이 둘의 합보다 크면 카드 몫이 남는다
        for n in range(cancel_kill.ORDERS):
            items, coupon, _, point = cancel_kill.order(n)
            self.assertGreater(min(price - discount for _, price, discount in items), coupon + point, n)

    def test_an_app_the_tool_did_not_kill_makes_the_round_invalid(self):
        for returncode in (None, 1, -15):
            result = cancel_kill.verdict({**self.CLEAN, 'app_returncode': returncode})
            self.assertEqual((False, False, 1), (result['valid'], result['passed'], len(result['failed'])), returncode)
            self.assertIn('무효', result['failed'][0])

    def test_an_unchecked_criterion_is_a_failure(self):
        counts = dict(self.CLEAN)
        del counts['over_canceled']
        result = cancel_kill.verdict(counts)
        self.assertFalse(result['passed'])
        self.assertIn('확인하지 못함', result['failed'][0])

    def test_every_sql_check_has_a_criterion(self):
        checks = cancel_kill.checks(300, 30)
        measured_by_client = {'unfinished_items', 'unexpected_responses', 'missing_delays'}
        self.assertEqual(set(cancel_kill.CRITERIA) - measured_by_client | set(cancel_kill.COMPARED)
                         | set(cancel_kill.REQUIRED), set(checks))


class DelayEvidenceQueryTest(unittest.TestCase):
    """만든 조회를 작은 DB에 실제로 돌린다."""

    def test_an_unknown_that_came_from_the_kill_is_not_evidence(self):
        database = sqlite3.connect(':memory:')
        database.executescript(
            'CREATE TABLE orders (id INTEGER, channel TEXT, order_ref TEXT);'
            'CREATE TABLE payment (id INTEGER, channel TEXT, order_ref TEXT);'
            'CREATE TABLE payment_leg (id INTEGER, payment_id INTEGER);'
            'CREATE TABLE payment_attempt (id INTEGER, leg_id INTEGER, operation TEXT, status TEXT, version INTEGER);')
        # 주문 1, 4, 7은 지연을 예약한 것이고 2는 아니다
        for order in (1, 2, 4, 7):
            database.execute('INSERT INTO orders VALUES (?, ?, ?)', (order, 'ONLINE', str(order)))
            database.execute('INSERT INTO payment VALUES (?, ?, ?)', (order, 'ONLINE', str(order)))
            database.execute('INSERT INTO payment_leg VALUES (?, ?)', (order, order))
        # (시도, Leg, version). 10은 응답 제한으로, 40은 죽을 때 SENDING이었다가 복구 조회가 실패해 version 2다
        for attempt, leg, version in ((10, 1, 2), (11, 1, 2), (20, 2, 2), (40, 4, 2), (70, 7, 1)):
            database.execute("INSERT INTO payment_attempt VALUES (?, ?, 'CANCEL', 'SUCCEEDED', ?)",
                             (attempt, leg, version))
        for sending, expected in (((), 2), ((40, 99), 1)):
            query = cancel_kill.checks(9, 3, sending)['unknown_delayed_cancels']
            self.assertEqual(expected, database.execute(query).fetchone()[0], sending)


class CancelEntryAttemptQueryTest(unittest.TestCase):
    """카드 취소 원장은 그 취소 건의 시도를 가리켜야 한다. 만든 조회를 작은 DB에 실제로 돌린다."""

    def count(self, method, cancel_id, attempt_id):
        database = sqlite3.connect(':memory:')
        database.executescript(
            'CREATE TABLE payment_leg (id INTEGER, method TEXT);'
            'CREATE TABLE payment_cancel (id INTEGER, attempt_id INTEGER);'
            'CREATE TABLE payment_entry (leg_id INTEGER, cancel_id INTEGER, attempt_id INTEGER, action TEXT);'
            "INSERT INTO payment_cancel VALUES (1, 10), (2, 20);")
        database.execute('INSERT INTO payment_leg VALUES (1, ?)', (method,))
        # 승인 원장은 취소 건이 없어도 세지 않는다
        database.execute("INSERT INTO payment_entry VALUES (1, NULL, 99, 'AUTHORIZE')")
        database.execute("INSERT INTO payment_entry VALUES (1, ?, ?, 'CANCEL')", (cancel_id, attempt_id))
        return database.execute(cancel_kill.checks(9, 3)['cancel_entry_wrong_attempt']).fetchone()[0]

    def test_which_cancel_entries_are_counted(self):
        cases = {('CARD', 1, 10): 0, ('CARD', 1, None): 1, ('CARD', 1, 20): 1, ('CARD', None, 10): 1,
                 ('POINT', 1, None): 0, ('POINT', 1, 10): 1, ('POINT', None, None): 1}
        for case, expected in cases.items():
            self.assertEqual(expected, self.count(*case), case)


class CancelClientTest(unittest.TestCase):

    def run_client(self, answers):
        sent = []

        def send(task):
            sent.append((task['item'], task['key']))
            return answers[task['item']].pop(0)

        tasks = [{'item': item, 'key': f'k-{item}'} for item in answers]
        client = cancel_kill.Client(tasks, send, threads=2, retry_seconds=0.01)
        client.start()
        self.assertTrue(client.wait(lambda: False, 5))
        client.stop()
        return client, sent

    def test_same_key_until_answered_and_a_new_key_after_rejection(self):
        client, sent = self.run_client({
            'A': [(None, None), (202, None), (409, 'CANCEL_IN_PROGRESS'), (200, None)],
            'B': [(422, 'CANCEL_REJECTED'), (200, None)]})
        self.assertEqual({'k-A'}, {key for item, key in sent if item == 'A'})
        self.assertEqual(2, len({key for item, key in sent if item == 'B'}))
        self.assertEqual((2, 1, 0, []), (client.done, client.new_keys, client.remaining, client.unexpected))

    def test_an_unexpected_answer_is_recorded_and_not_counted_as_done(self):
        client, _ = self.run_client({'A': [(500, None)]})
        self.assertEqual((0, 1), (client.done, len(client.unexpected)))


class OrderOutboxVerdictTest(unittest.TestCase):
    """주문 반영 실험의 판정 함수(Phase 6c 설계 6.3~6.5)."""

    CLEAN = {**{key: 0 for key in order_outbox.CRITERIA}, 'before_send': 2, 'applied_before_mark': 3}

    @staticmethod
    def log(event, received=1.0, answered=None, status=None):
        lines = [{'request': 1, 'eventId': event, 'receivedAt': int(received * 1e6)}]
        if answered is not None:
            lines.append({'request': 1, 'eventId': event, 'answeredAt': int(answered * 1e6), 'status': status})
        return lines

    def test_kill_states_read_the_proxy_log_up_to_the_kill(self):
        log = (self.log('before', answered=9.0, status=200) + self.log('after', answered=11.0, status=200)
               + self.log('refused', answered=9.0, status=409) + self.log('waiting')
               + self.log('done', answered=8.0, status=200))
        pending = ['never', 'before', 'after', 'refused', 'waiting']
        # done은 PENDING이 아니어서 어느 쪽에도 세지 않는다
        self.assertEqual({'before_send': 1, 'applied_before_mark': 1},
                         order_outbox.kill_states(pending, log, kill_at=10.0))

    def test_a_received_event_is_not_before_send_even_without_an_answer(self):
        self.assertEqual({'before_send': 0, 'applied_before_mark': 0},
                         order_outbox.kill_states(['a'], self.log('a'), kill_at=10.0))

    def test_any_of_the_retries_answered_before_the_kill_counts_once(self):
        log = self.log('a', answered=5.0, status=503) + self.log('a', answered=6.0, status=200) * 2
        self.assertEqual(1, order_outbox.kill_states(['a'], log, kill_at=10.0)['applied_before_mark'])

    def test_without_a_kill_time_nothing_is_applied_before_it(self):
        log = self.log('a', answered=6.0, status=200)
        self.assertEqual(0, order_outbox.kill_states(['a'], log, kill_at=None)['applied_before_mark'])

    def test_clean_counts_pass(self):
        self.assertEqual({'valid': True, 'passed': True, 'failed': []}, order_outbox.outbox_verdict(self.CLEAN))

    def test_the_criteria_are_the_ones_of_the_design(self):
        self.assertEqual({'missing_events', 'excess_events', 'outbox_not_sent_count', 'inbox_count',
                          'event_id_mismatch', 'order_status_mismatch', 'canceled_amount_mismatch', 'item_mismatch',
                          'orders_not_canceled', 'items_not_canceled', 'amount_not_full', 'sequence_mismatch',
                          'outbox_pending', 'outbox_parked', 'after_deadline', 'payment_side_failed'},
                         set(order_outbox.CRITERIA))

    def test_every_criterion_alone_fails_and_is_named(self):
        for key, label in order_outbox.CRITERIA.items():
            result = order_outbox.outbox_verdict({**self.CLEAN, key: 1})
            self.assertEqual((True, False, [f'{label}: 1']), (result['valid'], result['passed'], result['failed']), key)

    def test_a_missing_value_is_a_failure(self):
        counts = dict(self.CLEAN)
        del counts['missing_events']
        result = order_outbox.outbox_verdict(counts)
        self.assertFalse(result['passed'])
        self.assertIn('확인하지 못함', result['failed'][0])

    def test_a_round_without_either_state_is_invalid(self):
        for key in ('before_send', 'applied_before_mark'):
            for value in (0, None):
                result = order_outbox.outbox_verdict({**self.CLEAN, key: value})
                self.assertEqual((False, False), (result['valid'], result['passed']), (key, value))
                self.assertIn('무효', result['failed'][0])

    def test_window_p95_ignores_samples_outside_the_window(self):
        samples = [(9.9, 900.0), (10.0, 10.0), (15.0, 20.0), (20.0, 30.0), (20.1, 900.0)]
        self.assertEqual(30.0, order_outbox.window_p95(samples, 10.0, 20.0))

    def test_window_p95_without_samples_is_none_and_fails(self):
        self.assertIsNone(order_outbox.window_p95([(1.0, 5.0)], 10.0, 20.0))
        self.assertIsNone(order_outbox.window_p95([(1.0, 5.0)], None, None))
        verdict = order_outbox.load_verdict({'201:PAID': 5}, 100.0, missing=0, outage_p95=None, outage=True)
        self.assertFalse(verdict['passed'])

    def test_load_verdict_follows_responses_latency_and_reflection(self):
        ok = dict(responses={'201:PAID': 5}, p95=100.0, missing=0, outage_p95=200.0, outage=True)
        self.assertTrue(order_outbox.load_verdict(**ok)['passed'])
        for broken in ({'responses': {'201:PAID': 5, '503:NONE': 1}}, {'p95': 501.0}, {'p95': None},
                       {'outage_p95': 501.0}, {'missing': 1}, {'missing': None}):
            self.assertFalse(order_outbox.load_verdict(**{**ok, **broken})['passed'], broken)
        # 비용 측정은 지연의 기준을 회차마다 두지 않는다. 전의 jar와 견주는 값이다
        self.assertTrue(order_outbox.load_verdict({'201:PAID': 5}, 900.0)['passed'])

    def test_delivery_lag_is_in_milliseconds(self):
        rows = [(100.0, 100.0 + n / 1000) for n in range(1, 101)]
        self.assertEqual({'count': 100, 'p50_ms': 50.0, 'p95_ms': 95.0}, order_outbox.delivery_lag(rows))
        self.assertEqual({'count': 0, 'p50_ms': None, 'p95_ms': None}, order_outbox.delivery_lag([]))

    def test_paid_samples_are_read_from_the_k6_csv(self):
        text = ('metric_name,timestamp,metric_value,check\n'
                'http_reqs,1767000000100,1.000000,\n'
                'paid_ms,1767000000123,104.500000,\n')
        self.assertEqual([(1767000000.123, 104.5)], order_outbox.paid_samples(io.StringIO(text)))


class OrderOutboxEventTest(unittest.TestCase):
    """대상이 없거나 방식과 jar가 어긋난 회차는 무효다."""

    SUMMARY = {'responses': {'201:PAID': 5}, 'p95': 100.0, 'dropped': 0, 'started': 5, 'k6_exit_code': 0,
               'interrupted': False}
    OUTBOX = {'facts': 8, 'paid_payments': 8, 'outbox_events': 8}
    DIRECT = {'facts': 8, 'paid_payments': 8, 'outbox_events': 0}

    def judge(self, mode='outbox', outage=False, counts=None, **changed):
        values = dict(summary=self.SUMMARY, missing=0, outage_p95=100.0, order_audit={'missing_events': 0},
                      event_counts=counts or (self.DIRECT if mode == 'direct' else self.OUTBOX),
                      backlog={'at_ready': 3}, audit_passed=True, drained=True,
                      delivery={'completed': 10, 'received': 10})
        if mode == 'before':
            values.update(missing=None, order_audit=None, event_counts=None)
        values.update(changed)
        return order_outbox.judge_load(mode, outage, **values)

    def test_a_round_with_its_events_is_valid(self):
        self.assertEqual({'valid': True, 'passed': True, 'failed': []}, self.judge())
        self.assertEqual({'valid': True, 'passed': None, 'failed': []}, self.judge('direct'))
        self.assertEqual({'valid': True, 'passed': True, 'failed': []}, self.judge('before'))

    def test_a_round_without_event_targets_is_invalid_in_both_deliveries(self):
        for mode, passed in (('direct', None), ('outbox', False)):
            for counts in ({'facts': 0, 'paid_payments': 8}, {'facts': 7, 'paid_payments': 8},
                           {'facts': 4, 'paid_payments': 4}):
                rows = 0 if mode == 'direct' else counts['facts'] or 1
                verdict = self.judge(mode, counts={**counts, 'outbox_events': rows})
                self.assertEqual((False, passed), (verdict['valid'], verdict['passed']), (mode, counts))
                self.assertIn('이벤트 대상', verdict['failed'][-1])

    def test_the_outbox_rows_must_match_the_event_targets(self):
        verdict = self.judge(counts={**self.OUTBOX, 'outbox_events': 7})
        self.assertEqual((False, False), (verdict['valid'], verdict['passed']))
        self.assertIn('outbox_event 7행', verdict['failed'][0])

    def test_a_jar_that_does_not_fit_the_mode_is_invalid(self):
        self.assertFalse(self.judge('direct', counts=self.OUTBOX)['valid'])
        self.assertFalse(self.judge('outbox', counts=self.DIRECT)['valid'])
        self.assertIsNone(order_outbox.jar_problem('before', 0))

    def test_an_unchecked_reflection_is_not_read_as_zero(self):
        self.assertFalse(self.judge(missing=None)['passed'])

    def test_an_outage_without_a_backlog_is_invalid(self):
        verdict = self.judge(outage=True, backlog={'at_ready': 0})
        self.assertEqual((False, False), (verdict['valid'], verdict['passed']))
        self.assertTrue(self.judge('direct', outage=True, backlog=None)['valid'])

    def test_the_schema_must_fit_the_mode(self):
        for mode, tables, fits in (('before', '0', True), ('before', '1', False), ('direct', '1', True),
                                   ('direct', '0', False), ('outbox', '1', True), ('outbox', '0', False)):
            with mock.patch.object(environment, 'scalar', return_value=tables):
                if fits:
                    order_outbox.require_schema(mode)
                else:
                    with self.assertRaises(SystemExit, msg=(mode, tables)):
                        order_outbox.require_schema(mode)


class OrderOutboxLoadExperimentTest(unittest.TestCase):
    """load_experiment()의 조립. 앱, k6, SQL, 시계를 바꿔 끼운다."""

    def run_experiment(self, mode='outbox', counts=(8, 8, 8), backlog_counts=(3, 0), missing=(0,),
                       read_window=None, wait=None, delivery=('10', '10'), sent_late=0):
        facts, paid, rows = counts
        backlog, unreflected = list(backlog_counts), list(missing)
        clock = [1000.0]
        saved, self.calls = [], []

        def scalar(query, db='payment_lab'):
            if 'information_schema' in query:
                return '0' if mode == 'before' else '1'
            if 'sent_at >' in query:
                return str(sent_late)
            if 'MAX(received_at)' in query:
                return '1100.5'
            if 'received_at >' in query:
                return '0'
            if "state <> 'SENT'" in query:
                return str(backlog.pop(0))
            if 'order_lab.inbox_event' in query:
                return str(unreflected.pop(0))
            if 'outbox_event' in query:
                return str(rows)
            return str(facts if 'order_registration_id' in query else paid)

        def sleep(seconds):
            clock[0] += seconds

        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            (tmp / 'summary.json').write_text('{}')
            (tmp / 'k6.csv').write_text('metric_name,timestamp,metric_value\npaid_ms,1030000,50\n')
            os.utime(tmp / 'summary.json', (1100.0, 1100.0))
            load = mock.MagicMock(summary_file=tmp / 'summary.json')
            load.__enter__.return_value = load
            load.__exit__.side_effect = lambda *args: self.calls.append('k6_stopped') and False
            load.process.poll.return_value = 0
            load.result.return_value = {'responses': {'201:PAID': 5}, 'p95': 100.0, 'dropped': 0, 'started': 5,
                                        'k6_exit_code': 0, 'interrupted': False}
            if wait:
                load.wait.side_effect = wait
            order_app = mock.MagicMock()
            order_app.start.return_value = 1052.0
            patches = [mock.patch.object(environment, name, return_value=value) for name, value in (
                ('require_k6', None), ('reset_databases', None), ('reset_order_database', None),
                ('OrderApp', order_app), ('seed_orders', None), ('copy_orders_to_order_service', None),
                ('Load', load))]
            patches += [
                mock.patch.object(environment, 'scalar', side_effect=scalar),
                mock.patch.object(environment, 'sql', side_effect=lambda query, db='payment_lab':
                                  [list(delivery)] if 'COUNT(r.reg)' in query else []),
                mock.patch.object(order_outbox, 'prepare',
                                  return_value=(tmp / 'out.json', lambda suffix: tmp / suffix, 0.0)),
                mock.patch.object(order_outbox, 'payment_app', return_value=mock.MagicMock()),
                mock.patch.object(order_outbox, 'describe', return_value={}),
                mock.patch.object(order_outbox, 'wait_main_started', return_value=990.0),
                mock.patch.object(order_outbox, 'run_audit', return_value={'missing_events': 0}),
                mock.patch.object(order_outbox, 'finish',
                                  side_effect=lambda args, result, *rest: saved.append(result) or 0),
                mock.patch.object(channel, 'read_window',
                                  side_effect=read_window or (lambda *args: (990.0, [], {}, {}, '수집 실패'))),
                mock.patch.object(faults, 'drain', return_value=True),
                mock.patch.object(audit, 'run', return_value={'passed': True}),
                mock.patch.object(order_outbox.time, 'time', side_effect=lambda: clock[0]),
                mock.patch.object(order_outbox.time, 'sleep', side_effect=sleep),
            ]
            outage = mode != 'before'
            args = bench.parse(['order-outage' if outage else 'order-cost', '--mode', mode, '--jar', 'a',
                                '--order-jar', 'b', '--label', 'unit'])
            with contextlib.ExitStack() as stack:
                for patch in patches:
                    stack.enter_context(patch)
                order_outbox.load_experiment(args, outage)
        return saved[0]

    def test_the_outage_round_joins_the_backlog_the_reflection_and_the_counts(self):
        result = self.run_experiment(missing=(2, 0))
        self.assertEqual((True, True, []), tuple(result['verdict'][key] for key in ('valid', 'passed', 'failed')))
        self.assertEqual((3, 0, 0), (result['backlog']['at_ready'], result['backlog']['remaining'],
                                     result['unreflected_payments']))
        self.assertEqual({'facts': 8, 'paid_payments': 8, 'outbox_events': 8}, result['event_counts'])

    def test_unreflected_payments_after_the_limit_fail_the_round(self):
        result = self.run_experiment(missing=[2] * 200)
        self.assertEqual((2, None, False), (result['unreflected_payments'], result['reflected_after_seconds'],
                                            result['verdict']['passed']))

    def test_an_outage_that_left_no_backlog_is_invalid(self):
        result = self.run_experiment(backlog_counts=(0,))
        self.assertFalse(result['verdict']['valid'])

    def test_a_direct_round_without_event_targets_is_invalid(self):
        result = self.run_experiment('direct', counts=(0, 8, 0))
        self.assertEqual((False, None, 0), (result['verdict']['valid'], result['verdict']['passed'],
                                            result['unreflected_payments']))

    def test_the_before_round_has_nothing_to_reflect(self):
        result = self.run_experiment('before')
        self.assertEqual((True, None, None), (result['verdict']['valid'], result['event_counts'],
                                              result['unreflected_payments']))

    def test_a_failure_does_not_wait_for_the_window_reader(self):
        release = threading.Event()
        self.addCleanup(release.set)

        def sleeping(*args):
            release.wait(30)

        started = time.monotonic()
        with self.assertRaises(SystemExit):
            self.run_experiment('before', read_window=sleeping, wait=SystemExit('k6가 끝나지 않습니다'))
        self.assertLess(time.monotonic() - started, 5)
        self.assertEqual(['k6_stopped'], self.calls)


class OrderOutboxDeadlineTest(unittest.TestCase):
    """기한 뒤에 받거나 보낸 것은 늦게 세어도 기한 안의 것이 아니다."""

    LOAD_ENDED = 1000.0

    def load(self, ended=True):
        summary = mock.Mock(**{'stat.return_value.st_mtime': self.LOAD_ENDED})
        return mock.Mock(summary_file=summary, **{'process.poll.return_value': 0 if ended else None})

    def reflected(self, mode, received, now):
        """received는 확정 사실마다의 수신 시각이다. 가짜 조회는 SQL의 기한을 그대로 따른다."""
        def scalar(query, db='payment_lab'):
            limit = float(re.search(r'received_at <= FROM_UNIXTIME\(([0-9.]+)\)', query)[1])
            seen = [at for at in received if at <= min(limit, clock[0])]
            if 'MAX(received_at)' in query:
                return str(max(seen, default=0))
            return str(len(received) - len(seen))

        clock = [now]
        with mock.patch.object(environment, 'scalar', side_effect=scalar), \
                mock.patch.object(order_outbox.time, 'time', side_effect=lambda: clock[0]), \
                mock.patch.object(order_outbox.time, 'sleep',
                                  side_effect=lambda seconds: clock.__setitem__(0, clock[0] + seconds)):
            return order_outbox.wait_reflected(mode, self.LOAD_ENDED)

    def test_the_last_event_just_after_the_deadline_is_missing_even_when_counted_late(self):
        # 밀림을 기다리다 150초 뒤에야 처음 세는 경우와, 기한을 걸쳐 세는 경우
        for now in (1150.0, 1001.0):
            self.assertEqual((1, None), self.reflected('outbox', [999.0, 1120.5], now), now)
        self.assertEqual((0, 119.5), self.reflected('outbox', [999.0, 1119.5], 1150.0))

    def test_the_direct_round_counts_what_arrived_within_a_minute(self):
        self.assertEqual((1, None), self.reflected('direct', [999.0, 1060.5], 1090.0))

    def backlog(self, sent, now, ready=900.0):
        """sent는 준비 전에 만든 이벤트마다의 보낸 시각이다."""
        def scalar(query, db='payment_lab'):
            if 'MAX(sent_at)' in query:
                return str(max(at for at in sent if at <= clock[0]))
            late = re.search(r'sent_at > FROM_UNIXTIME\(([0-9.]+)\)', query)
            return str(sum(at > clock[0] or bool(late) and at > float(late[1]) for at in sent))

        clock = [now]
        with mock.patch.object(environment, 'scalar', side_effect=scalar), \
                mock.patch.object(order_outbox.time, 'time', side_effect=lambda: clock[0]), \
                mock.patch.object(order_outbox.time, 'sleep',
                                  side_effect=lambda seconds: clock.__setitem__(0, clock[0] + seconds)):
            return order_outbox.wait_backlog(self.load(), ready)

    def test_a_backlog_cleared_after_the_deadline_is_unresolved(self):
        for now in (1150.0, 1000.0):
            found = self.backlog([950.0, 1120.25], now)
            self.assertEqual((None, '해소되지 않음', 1),
                             (found['seconds'], found['unresolved'], found['remaining']), now)
        self.assertEqual(0, self.backlog([950.0, 1119.0], 1000.0)['remaining'])

    def delivered(self, sent, now, restarted=0.0):
        """강제 종료 실험의 대기. 기한은 다시 띄우고 720초다. sent는 이벤트마다의 보낸 시각이다."""
        def scalar(query, db='payment_lab'):
            late = re.search(r'sent_at > FROM_UNIXTIME\(([0-9.]+)\)', query)
            return str(sum(at > clock[0] or bool(late) and at > float(late[1]) for at in sent))

        clock = [now]
        with mock.patch.object(environment, 'scalar', side_effect=scalar), \
                mock.patch.object(order_outbox.time, 'time', side_effect=lambda: clock[0]), \
                mock.patch.object(order_outbox.time, 'sleep',
                                  side_effect=lambda seconds: clock.__setitem__(0, clock[0] + seconds)):
            return order_outbox.wait_delivered('outbox', restarted)

    def test_an_event_sent_after_the_kill_deadline_fails_the_round_even_when_counted_late(self):
        # 기한을 걸쳐 기다리는 경우와, 기한이 지난 뒤에야 처음 세는 경우
        for now in (700.0, 730.0):
            self.assertEqual(1, self.delivered([10.0, 720.5], now, restarted=0.001)['after_deadline'], now)
        self.assertEqual(0, self.delivered([10.0, 719.5], 700.0, restarted=0.001)['after_deadline'])

    def test_the_backlog_time_ends_when_the_last_event_was_sent_not_when_it_was_seen(self):
        self.assertEqual(50.25, self.backlog([910.0, 950.25], 1000.0)['seconds'])


class OrderOutboxEvidenceTest(unittest.TestCase):
    """전송하지 않는 jar의 회차는 무효다."""

    def test_the_kill_round_needs_an_accepted_request_before_the_kill(self):
        received = {'request': 1, 'eventId': 'a', 'receivedAt': 5_000_000}

        def answered(at, status):
            return [received, {'request': 1, 'eventId': 'a', 'answeredAt': int(at * 1e6), 'status': status}]

        self.assertIsNone(order_outbox.kill_delivery_problem(answered(6, 200), 10.0))
        self.assertIn('받은 요청이 없습니다', order_outbox.kill_delivery_problem([], 10.0))
        for log, kill_at in (([received], 10.0), (answered(11, 200), 10.0), (answered(6, 503), 10.0),
                             (answered(6, 200), None)):
            self.assertIn('2xx', order_outbox.kill_delivery_problem(log, kill_at), (log, kill_at))

    def test_the_direct_outage_needs_most_completed_payments_delivered(self):
        for completed, received, fine in ((100, 100, True), (100, 90, True), (100, 89, False), (100, 0, False),
                                          (0, 0, False)):
            reason = order_outbox.outage_delivery_problem({'completed': completed, 'received': received})
            self.assertEqual(fine, reason is None, (completed, received))

    def test_the_direct_outage_without_delivery_is_invalid_and_recorded(self):
        case = OrderOutboxLoadExperimentTest('run_experiment')
        result = case.run_experiment('direct', counts=(8, 8, 0), delivery=('10', '0'))
        self.assertEqual((False, None), (result['verdict']['valid'], result['verdict']['passed']))
        self.assertEqual({'completed': 10, 'received': 0}, result['delivered_before_kill'])
        self.assertTrue(case.run_experiment('direct', counts=(8, 8, 0))['verdict']['valid'])

    def test_payments_are_counted_up_to_two_seconds_before_the_kill(self):
        with mock.patch.object(environment, 'sql', return_value=[['3', '2']]) as sql:
            self.assertEqual({'completed': 3, 'received': 2}, order_outbox.delivered_before(100.0, 130.0))
        query = sql.call_args.args[0]
        self.assertIn('p.updated_at >= FROM_UNIXTIME(100.000000)', query)
        self.assertIn('p.updated_at < FROM_UNIXTIME(128.000000)', query)
        self.assertIn('i.received_at < FROM_UNIXTIME(130.000000)', query)


class AppEnvironmentTest(unittest.TestCase):
    """도구를 돌리는 셸의 설정이 앱에 새어 들어가지 않는다."""

    PARENT = {'SPRING_DATASOURCE_URL': 'jdbc:mysql://elsewhere/db', 'SPRING_DATASOURCE_USERNAME': 'other',
              'SPRING_DATASOURCE_PASSWORD': 'other', 'SPRING_APPLICATION_JSON': '{}', 'ORDER_DB_URL': 'x',
              'PAYMENT_ORDER_SERVICE_URL': 'http://elsewhere', 'payment.outbox.senders': '8',
              'SERVER_ADDRESS': '0.0.0.0', 'MANAGEMENT_SERVER_ADDRESS': '0.0.0.0', 'PATH': '/bin',
              # 시스템 속성은 환경 변수로 준 설정보다 우선한다
              **dict.fromkeys(('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'),
                              '-Dspring.datasource.url=jdbc:mysql://elsewhere/db')}

    def launched(self, app):
        with mock.patch.dict(os.environ, self.PARENT, clear=True), \
                mock.patch.object(environment, 'require_free_ports'), \
                mock.patch.object(environment, 'java', return_value='java'), \
                mock.patch.object(environment.App, '_launch') as launch:
            app.start()
        return launch.call_args

    def test_jvm_options_of_the_shell_do_not_reach_the_apps(self):
        for app in (environment.OrderApp('a.jar', 'a.log'), environment.App('a.jar', 'a.log', 'http://a')):
            env = self.launched(app).args[1]
            self.assertFalse([key for key, value in env.items() if 'elsewhere' in value])

    def test_the_order_service_gets_the_measurement_database(self):
        command, env, url = self.launched(environment.OrderApp('a.jar', 'a.log')).args
        self.assertIn('localhost:13306/order_lab', env['SPRING_DATASOURCE_URL'])
        self.assertEqual(env['ORDER_DB_URL'], env['SPRING_DATASOURCE_URL'])
        self.assertEqual(('root', 'root', '/bin'), (env['SPRING_DATASOURCE_USERNAME'],
                                                    env['SPRING_DATASOURCE_PASSWORD'], env['PATH']))
        self.assertFalse({'PAYMENT_ORDER_SERVICE_URL', 'SPRING_APPLICATION_JSON', 'SERVER_ADDRESS',
                          'payment.outbox.senders'} & set(env))

    def test_the_payment_app_does_not_inherit_the_order_service_settings(self):
        env = self.launched(environment.App('a.jar', 'a.log', 'http://a')).args[1]
        self.assertIn('localhost:13306/payment_lab', env['SPRING_DATASOURCE_URL'])
        self.assertFalse({'PAYMENT_ORDER_SERVICE_URL', 'ORDER_DB_URL', 'SPRING_APPLICATION_JSON',
                          'MANAGEMENT_SERVER_ADDRESS', 'payment.outbox.senders'} & set(env))

    def test_the_order_service_is_ready_only_on_404_with_the_client_token(self):
        launch = self.launched(environment.OrderApp('a.jar', 'a.log'))
        self.assertEqual({'headers': {'X-Client-Token': environment.ORDER_CLIENT_TOKEN}, 'ready_status': 404},
                         launch.kwargs)
        statuses, tokens = [401, 500, 200, 404], []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                tokens.append(self.headers['X-Client-Token'])
                self.send_response(statuses.pop(0))
                self.send_header('Content-Length', '0')
                self.end_headers()

            def log_message(self, *args):
                pass

        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        with mock.patch.object(environment.time, 'sleep'):
            environment.wait_http(f'http://127.0.0.1:{server.server_port}/', 10, **launch.kwargs)
        self.assertEqual(([], [environment.ORDER_CLIENT_TOKEN] * 4), (statuses, tokens))


class OrderOutboxBlockedTest(unittest.TestCase):

    def test_negative_counts_are_refused(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            bench.parse(['outbox-blocked', '--jar', 'a', '--label', 'x', '--counts', '0', '-1'])

    def test_a_query_that_does_not_return_a_full_batch_fails_the_run(self):
        def sql(text, db='payment_lab'):
            # 후보 9건과 시간 한 줄
            return [['1', 'x']] * 9 + [['elapsed', '100']] if 'SYSDATE' in text else []

        with tempfile.TemporaryDirectory() as tmp:
            patches = [mock.patch.object(environment, name, return_value=value) for name, value in (
                ('require_free_ports', None), ('require_mocks', None), ('reset_databases', None),
                ('describe', {}), ('App', mock.MagicMock()), ('scalar', '2027-01-01 00:00:00'))]
            patches += [mock.patch.object(environment, 'WORK', pathlib.Path(tmp)),
                        mock.patch.object(environment, 'sql', side_effect=sql)]
            args = bench.parse(['outbox-blocked', '--jar', __file__, '--label', 'unit', '--repeats', '1'])
            with contextlib.ExitStack() as stack, self.assertRaisesRegex(SystemExit, '9건'):
                for patch in patches:
                    stack.enter_context(patch)
                order_outbox.outbox_blocked(args)


class OrderOutboxSqlTest(unittest.TestCase):

    def test_the_audit_has_one_statement_per_counted_name(self):
        outbox = order_outbox.audit_statements(orders=300, outbox=True)
        self.assertEqual(set(order_outbox.CRITERIA) - {'payment_side_failed', 'after_deadline'}, set(outbox))
        direct = order_outbox.audit_statements(orders=300, outbox=False)
        # 직접 전송은 outbox_event가 비어 있어 그 표를 보는 조회를 돌리지 않는다
        self.assertFalse([key for key, query in direct.items() if 'outbox_event' in query])
        # 부하 실험에는 취소가 없어 강제 종료의 고정 기대값을 보지 않는다
        load = order_outbox.audit_statements()
        self.assertFalse({'orders_not_canceled', 'sequence_mismatch', 'inbox_count'} & set(load))

    def test_the_blocked_query_is_the_one_the_app_runs(self):
        source = (REPO / 'src/main/java/com/paymentlab/outbox/infrastructure/OutboxStore.java').read_text()
        constants = {}
        for name in ('CLAIMABLE', 'CANDIDATES'):
            expression = re.search(rf'private static final String {name} = (.*?);\n', source, re.S)[1]
            constants[name] = ''.join(constants[word] if word else literal for literal, word in
                                      re.findall(r'"((?:[^"\\]|\\.)*)"|\b([A-Z_]+)\b', expression))
        self.assertEqual(constants['CANDIDATES'], order_outbox.CANDIDATES)
        self.assertEqual(7, order_outbox.CANDIDATES.count('?'))
        self.assertNotIn('?', order_outbox.candidates_sql('2027-01-01 00:00:00.000000', 10))


class OrderOutboxCommandTest(unittest.TestCase):

    def parse(self, *argv):
        return bench.parse([argv[0], '--jar', 'a', '--order-jar', 'b', '--label', 'x', *argv[1:]])

    def test_the_defaults_are_the_design_values(self):
        args = self.parse('order-outage', '--mode', 'outbox')
        self.assertEqual((100, 30, 120, 30, 30), (args.rps, args.warm, args.seconds, args.kill_at, args.down))
        self.assertEqual({}, order_outbox.non_design(args))
        self.assertEqual({}, order_outbox.non_design(self.parse('outbox-kill', '--mode', 'direct')))
        self.assertEqual({}, order_outbox.non_design(self.parse('order-cost', '--mode', 'before')))

    def test_a_shortened_round_cannot_pass(self):
        args = self.parse('outbox-kill', '--mode', 'outbox', '--orders', '30')
        self.assertEqual({'orders': 30}, order_outbox.non_design(args))
        verdict = order_outbox.mark_reduced({'valid': True, 'passed': True, 'failed': []}, args)
        self.assertEqual((True, False, {'orders': 30}), (verdict['valid'], verdict['passed'], verdict['non_design']))
        self.assertIn('orders=30', verdict['failed'][0])

    def test_the_modes_of_each_command(self):
        for argv in (('outbox-kill', '--mode', 'before'), ('order-cost', '--mode', 'direct')):
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                self.parse(*argv)

    def test_the_outage_must_end_inside_the_load(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            self.parse('order-outage', '--mode', 'outbox', '--seconds', '60')


class FakeApp:
    """강제 종료와 재시작만 흉내 낸다."""

    def __init__(self, died=None, ready=600.0):
        self.process = mock.Mock(returncode=died)
        self.process.poll.side_effect = lambda: self.process.returncode
        self.ready = ready
        self.calls = []

    def kill(self):
        self.calls.append('kill')
        self.process.returncode = -9

    def start(self):
        self.calls.append('start')
        return self.ready


class FakeClient:
    """첫 대기에서 done_at_first만큼, 그 뒤의 대기에서 전부 끝낸다."""

    def __init__(self, tasks, done_at_first):
        self.total = len(tasks)
        self.done_at_first = done_at_first
        self.done, self.remaining, self.new_keys = 0, self.total, 0
        self.unexpected, self.responses = [], {}
        self.changed = threading.Condition()
        self.timeouts = []

    def start(self):
        pass

    def stop(self):
        pass

    def wait(self, reached, timeout):
        self.timeouts.append(timeout)
        self.done = self.done_at_first if len(self.timeouts) == 1 else self.total
        self.remaining = self.total - self.done
        return True


class ExperimentTest(unittest.TestCase):
    """experiment()의 흐름. 앱, 클라이언트, SQL을 바꿔 끼운다. 주문 3건(품목 9개, 지연 예약 1건)이다."""

    SQL = {**{key: 0 for key in cancel_kill.CRITERIA
              if key not in ('unfinished_items', 'unexpected_responses', 'missing_delays')},
           'compared_cancels': 9, 'compared_provider_cancels': 9, 'unknown_delayed_cancels': 1}
    # 죽인 직후 진행 중이던 취소 2건과 그 최종 상태. (상태, 건수, 마지막 확정 시각)
    INTERRUPTED = [['COMPLETED', '1', '607.5'], ['NOT_PROCESSED', '1', '912.25']]

    def run_experiment(self, app=None, done_at_first=4, armed=1, client_class=None, send=None, interrupted=None,
                       statuses=(('COMPLETED', '9'),), **hooks):
        app = app or FakeApp()
        made, drained = [], []
        self.audited = []

        def client(tasks, sender):
            made.append(FakeClient(tasks, done_at_first))
            return made[0]

        interrupted = self.INTERRUPTED if interrupted is None else interrupted
        queried = []

        def sql(query, db='payment_lab'):
            queried.append(query)
            if query.startswith('SELECT id FROM payment_cancel'):
                return [['7'], ['8']]
            if 'WHERE id IN (7,8)' in query:
                return interrupted
            if query.startswith('SELECT id FROM payment_attempt'):
                return [['5'], ['6']]
            return [list(row) for row in statuses]

        patches = [
            mock.patch.object(cancel_kill, 'ORDERS', 3),
            mock.patch.object(cancel_kill, 'earn_points'),
            mock.patch.object(cancel_kill, 'seed_orders'),
            mock.patch.object(cancel_kill, 'pay', side_effect=lambda n: n + 1),
            mock.patch.object(cancel_kill, 'arm_delays', return_value=armed),
            mock.patch.object(cancel_kill, 'audit',
                              side_effect=lambda *args: self.audited.append(args) or dict(self.SQL)),
            mock.patch.object(environment, 'scalar', side_effect=lambda query, db='payment_lab':
                              '950.0' if 'UNIX_TIMESTAMP' in query else '0'),
            mock.patch.object(environment, 'sql', side_effect=sql),
            mock.patch.object(faults, 'drain', side_effect=lambda timeout: drained.append(timeout) or True),
            mock.patch.object(cancel_kill.time, 'time', return_value=500.0),
            mock.patch.object(cancel_kill.time, 'sleep'),
            mock.patch.object(cancel_kill, 'Client', client_class or client),
        ]
        if send:
            patches.append(mock.patch.object(cancel_kill, 'send_cancel', send))
        with contextlib.ExitStack() as stack, contextlib.redirect_stdout(io.StringIO()):
            for patch in patches:
                stack.enter_context(patch)
            result = cancel_kill.experiment(app, **hooks)
        return result, app, made, drained

    def test_kill_restart_and_deadline_from_the_restart(self):
        result, app, made, drained = self.run_experiment()
        self.assertEqual(['kill', 'start'], app.calls)
        self.assertEqual((True, []), (result['verdict']['passed'], result['verdict']['failed']))
        self.assertEqual((4, -9, 1, 1), (result['completed_at_kill'], result['app_returncode'],
                                         result['expected_delays'], result['unknown_delayed_cancels']))
        # 재시작해 상태 점검이 성공한 600초부터 720초다. 지금은 500초다
        self.assertEqual(820.0, made[0].timeouts[1])
        self.assertEqual([820.0], drained)

    def test_recovery_time_is_measured_only_for_the_cancels_cut_by_the_kill(self):
        result, _, _, _ = self.run_experiment()
        self.assertEqual(2, result['in_progress_at_kill'])
        self.assertEqual({'COMPLETED': 1, 'NOT_PROCESSED': 1}, result['interrupted_statuses'])
        # 재시작 600초부터. 전체 완료(950초)와 따로 남긴다
        self.assertEqual((312.25, 350.0), (result['seconds_to_recover_interrupted'], result['seconds_to_all_done']))

    def test_attempts_cut_while_sending_are_kept_out_of_the_delay_evidence(self):
        result, _, _, _ = self.run_experiment()
        self.assertEqual([5, 6], result['sending_at_kill'])
        self.assertEqual((True, 3, 30, [5, 6]), (self.audited[0][0], self.audited[0][1], self.audited[0][2],
                                                  self.audited[0][3]))

    def test_all_done_time_needs_every_item_completed_and_nothing_in_progress(self):
        for statuses in ((('COMPLETED', '8'),), (('COMPLETED', '9'), ('IN_PROGRESS', '1')), ()):
            result, _, _, _ = self.run_experiment(statuses=statuses)
            self.assertIsNone(result['seconds_to_all_done'], statuses)
        result, _, _, _ = self.run_experiment(statuses=(('COMPLETED', '9'), ('NOT_PROCESSED', '1')))
        self.assertEqual(350.0, result['seconds_to_all_done'])

    def test_recovery_time_is_unknown_while_one_of_them_is_still_in_progress(self):
        result, _, _, _ = self.run_experiment(interrupted=[['COMPLETED', '1', '607.5'], ['IN_PROGRESS', '1', 'NULL']])
        self.assertIsNone(result['seconds_to_recover_interrupted'])
        self.assertEqual({'COMPLETED': 1, 'IN_PROGRESS': 1}, result['interrupted_statuses'])

    def test_everything_done_before_the_kill_is_invalid(self):
        result, app, _, _ = self.run_experiment(done_at_first=9)
        self.assertEqual([], app.calls)
        self.assertEqual((False, False), (result['verdict']['valid'], result['verdict']['passed']))
        self.assertIsNone(result['app_returncode'])

    def test_an_app_that_died_by_itself_is_not_killed_and_is_invalid(self):
        result, app, _, drained = self.run_experiment(app=FakeApp(died=1))
        self.assertEqual([], app.calls)
        self.assertEqual((False, 1), (result['verdict']['valid'], result['app_returncode']))
        # 앱이 없으므로 복구를 오래 기다리지 않는다
        self.assertEqual([10], drained)

    def test_no_armed_delay_fails(self):
        result, _, _, _ = self.run_experiment(armed=0)
        self.assertEqual([f"{cancel_kill.CRITERIA['missing_delays']}: 1"], result['verdict']['failed'])

    def test_the_hooks_run_around_the_kill_and_replace_the_seeding(self):
        calls = []
        app = FakeApp()
        app.calls = calls
        result, _, _, _ = self.run_experiment(
            app=app, seed=lambda: calls.append('seed'), before_kill=lambda: calls.append('before_kill'),
            while_down=lambda: calls.append('while_down'))
        self.assertEqual(['seed', 'before_kill', 'kill', 'while_down', 'start'], calls)
        self.assertTrue(result['verdict']['passed'])

    def test_a_thread_that_died_of_a_tool_error_cannot_pass(self):
        def send(task):
            raise KeyError('paymentId')

        result, app, _, _ = self.run_experiment(client_class=cancel_kill.Client, send=send)
        self.assertEqual([], app.calls)
        self.assertFalse(result['verdict']['passed'])
        self.assertIn('도구 오류', result['unexpected'][0])


class RunTest(unittest.TestCase):
    """결과 기록과 장애 주입 되돌리기의 순서."""

    def test_a_failed_restore_keeps_the_result_and_still_fails(self):
        def recreate(enabled):
            if not enabled:
                raise SystemExit('docker compose 실패')

        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            app = mock.MagicMock()
            app.__enter__.return_value = app
            patches = [mock.patch.object(environment, name, return_value=value) for name, value in (
                ('require_free_ports', None), ('require_free_disk', None), ('require_mocks', None),
                ('clock_skew', 0.0), ('reset_databases', None), ('describe', {}), ('App', app))]
            patches += [mock.patch.object(environment, 'WORK', tmp),
                        mock.patch.object(cancel_kill, '_recreate_mocks', recreate),
                        mock.patch.object(cancel_kill.shutil, 'which', return_value=None),
                        mock.patch.object(cancel_kill, 'summarize'),
                        mock.patch.object(cancel_kill, 'experiment',
                                          return_value={'verdict': {'valid': True, 'passed': True, 'failed': []}})]
            args = bench.parser().parse_args(['cancel-kill', '--jar', __file__, '--label', 'unit'])
            with contextlib.ExitStack() as stack, self.assertRaises(SystemExit):
                for patch in patches:
                    stack.enter_context(patch)
                cancel_kill.run(args)
            result = json.loads((tmp / 'results' / 'unit.json').read_text())
        self.assertEqual((False, True), (result['passed'], result['verdict']['passed']))
        self.assertIn('docker compose 실패', result['fault_restore_error'])


class FaultsLeftOnTest(unittest.TestCase):
    """장애 주입이 켜진 채 남은 Mock으로는 다른 측정을 시작하지 않는다."""

    def require_mocks(self, status, **kwargs):
        error = urllib.error.HTTPError('http://x', status, 'x', {}, io.BytesIO(b''))
        with mock.patch.object(environment, 'wait_http'), \
                mock.patch.object(urllib.request, 'urlopen', side_effect=error):
            environment.require_mocks(**kwargs)

    def test_measurements_stop_and_point_to_up(self):
        self.require_mocks(404)
        with self.assertRaises(SystemExit) as raised:
            self.require_mocks(400)
        self.assertIn('bench.py up', str(raised.exception))
        # cancel-kill은 스스로 켜고 끄므로 보지 않는다
        self.require_mocks(400, faults_off=False)


class CancelPostTest(unittest.TestCase):

    def test_an_error_without_json_is_an_answer_and_a_cut_connection_is_not(self):
        error = urllib.error.HTTPError('http://x', 500, 'x', {}, io.BytesIO(b'<html>'))
        for raised, expected in ((error, (500, {})), (ConnectionRefusedError(), (None, None))):
            with mock.patch.object(urllib.request, 'urlopen', side_effect=raised):
                self.assertEqual(expected, cancel_kill.post('/x', {}, {}), raised)


class MockFaultTest(unittest.TestCase):
    """장애 주입은 이 명령에서만 켜지고, 중간에 끊겨도 기본값으로 돌아간다."""

    def test_compose_defaults_to_off_on_both_mocks(self):
        text = (REPO / 'bench/payment/compose.yml').read_text()
        self.assertEqual(2, text.count('MOCKPG_ADMIN_FAULT_INJECTION_ENABLED: "${BENCH_MOCK_FAULTS:-false}"'))

    def test_faults_are_restored_when_the_run_is_interrupted(self):
        for error in (KeyboardInterrupt, SystemExit, RuntimeError):
            seen = []
            with mock.patch.object(environment, 'compose',
                                   side_effect=lambda *args: seen.append((os.environ.get('BENCH_MOCK_FAULTS'), args))), \
                    mock.patch.object(environment, 'wait_mocks'), \
                    mock.patch.object(environment, 'require_faults'), \
                    self.assertRaises(error):
                with cancel_kill.mock_faults():
                    raise error()
            self.assertEqual(['true', 'false'], [value for value, _ in seen], error)
            for _, args in seen:
                self.assertEqual(('up', '-d', '--force-recreate', '--no-deps', 'mock-a', 'mock-b'), args)
            self.assertNotIn('BENCH_MOCK_FAULTS', os.environ)


class ChannelTest(unittest.TestCase):
    ONLINE = {'started': 10, 'responses': {'201:PAID': 8, '201:FAILED': 2}, 'p95': 120.0}
    POS = {'started': 5, 'responses': {'201:PAID': 5}, 'p95': 110.0}
    CLEAN = {'dropped': 0, 'k6_exit_code': 0, 'interrupted': False}

    def problem(self, online=None, pos=None, load=None, failed=None):
        return channel.problem({**self.CLEAN, **(load or {}), 'online': {**self.ONLINE, **(online or {})},
                                'pos': None if pos is False else {**self.POS, **(pos or {})}},
                               failed or {'ONLINE': 2, 'POS': 0})

    def test_failed_payments_do_not_invalidate_the_run(self):
        self.assertIsNone(self.problem())
        self.assertIsNone(self.problem(pos=False, failed={'ONLINE': 2}))

    def test_problems_of_either_channel_invalidate_the_run(self):
        self.assertIn('버려진', self.problem(load={'dropped': 1}))
        self.assertIn('비정상', self.problem(load={'k6_exit_code': 99}))
        self.assertIn('끝나지 않은', self.problem(online={'started': 11}))
        self.assertIn('끝나지 않은', self.problem(pos={'started': 6}))
        self.assertIn('응답이 없', self.problem(pos={'started': 0, 'responses': {}}))
        self.assertIn('FAILED', self.problem(failed={'ONLINE': 3, 'POS': 0}))
        self.assertIn('FAILED', self.problem(failed={'ONLINE': 2, 'POS': 1}))

    def test_only_payments_whose_every_attempt_hit_the_limit_are_limit_failures(self):
        # (채널, 결제 상태, 시도 수, BULKHEAD_FULL 시도 수, 결제 수)
        rows = [('ONLINE', 'PAID', 1, 0, 90), ('ONLINE', 'PAID', 2, 1, 4), ('ONLINE', 'FAILED', 2, 2, 5),
                ('ONLINE', 'FAILED', 2, 1, 1), ('POS', 'FAILED', 0, 0, 1)]
        # (채널, 결제사, BULKHEAD_FULL 시도 수)
        rejected = [('ONLINE', 'A', 10), ('ONLINE', 'B', 5)]
        counts = channel.limit_failures(rows, rejected, {'ONLINE': 100, 'POS': 10})
        self.assertEqual({'failed': 6, 'limited': 5, 'other_failed': 1, 'limited_ratio': 0.05, 'failover_paid': 4,
                          'rejected_by_provider': {'A': 10, 'B': 5}}, counts['ONLINE'])
        self.assertEqual({'failed': 1, 'limited': 0, 'other_failed': 1, 'limited_ratio': 0.0, 'failover_paid': 0,
                          'rejected_by_provider': {'A': 0, 'B': 0}}, counts['POS'])

    def test_acquire_p95_uses_only_what_the_window_added(self):
        before = {0.01: 1000.0, 0.1: 1000.0, float('inf'): 1000.0}
        after = {0.01: 1090.0, 0.1: 1100.0, float('inf'): 1100.0}
        # 늘어난 100건의 95번째는 0.01~0.1초 구간의 절반 지점이다
        self.assertAlmostEqual(55.0, channel.added_percentile_ms(before, after, 0.95))
        self.assertIsNone(channel.added_percentile_ms(before, before, 0.95))

    def test_buckets_and_gauges_are_read_from_the_scrape(self):
        text = ('hikaricp_connections_acquire_seconds_bucket{pool="HikariPool-1",le="0.01"} 3\n'
                'hikaricp_connections_acquire_seconds_bucket{pool="HikariPool-1",le="+Inf"} 4\n'
                'payment_gateway_bulkhead_online_available{provider="A"} 16.0\n')
        self.assertEqual({0.01: 3.0, float('inf'): 4.0},
                         channel.buckets(text, 'hikaricp_connections_acquire_seconds'))
        self.assertEqual({'A': 16.0}, channel.gauges(text, 'payment_gateway_bulkhead_online_available', 'provider'))

    def test_a_reservation_that_did_not_take_effect_stops_the_run(self):
        channel.require_reserved({'A': 16.0, 'B': 16.0}, 4)
        channel.require_reserved({'A': 20.0, 'B': 20.0}, 0)
        for seen in ({'A': 20.0, 'B': 20.0}, {'A': 16.0}, {}):
            with self.assertRaises(SystemExit):
                channel.require_reserved(seen, 4)

    def test_more_load_than_seeded_orders_is_rejected(self):
        for extra in (['--seconds', '201'], ['--warm', '201']):
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                bench.parse(['channel', '--jar', 'x', '--label', 'x', '--online', '500', '--pos', '5',
                             '--reserved', '0', *extra])

    def test_pos_metrics_are_read_apart_from_online(self):
        def counter(count):
            return {'values': {'count': count}}

        summary = {'metrics': {'resp_201_PAID': counter(10), 'pos_resp_201_PAID': counter(5),
                               'started': counter(10), 'pos_started': counter(5),
                               'paid_ms': {'values': {'p(95)': 120.0}}, 'pos_paid_ms': {'values': {'p(95)': 90.0}}}}
        online, pos = measure.load_summary(summary), measure.load_summary(summary, 'pos_')
        self.assertEqual((10, {'201:PAID': 10}, 120.0), (online['started'], online['responses'], online['p95']))
        self.assertEqual((5, {'201:PAID': 5}, 90.0), (pos['started'], pos['responses'], pos['p95']))

    def test_the_acquire_window_read_late_is_not_used(self):
        texts = ['x_bucket{le="+Inf"} 0\n', 'x_bucket{le="+Inf"} 10\n']
        load = mock.Mock(**{'main_started.return_value': 1000.0})
        # (읽은 시각 두 개, 본 구간 10초의 획득 시간을 쓰는가)
        for read_at, used in (((1001.0, 1011.0), True), ((1003.0, 1011.0), False), ((1001.0, 1012.5), False)):
            with mock.patch.object(channel, 'ACQUIRE', 'x'), \
                    mock.patch.object(channel, 'scrape', side_effect=list(texts)), \
                    mock.patch.object(channel.time, 'time', side_effect=[1000.0, read_at[0], 1000.0, read_at[1]]), \
                    mock.patch.object(channel.time, 'sleep'):
                main_start, window, before, after, reason = channel.read_window(load, 0, 10)
            self.assertEqual((1000.0, list(read_at)), (main_start, window))
            self.assertEqual(used, before is not None and after is not None, read_at)
            self.assertEqual(None if used else '늦게 읽음', reason, read_at)

    def test_the_acquire_window_says_why_it_could_not_be_read(self):
        load = mock.Mock(**{'main_started.return_value': None, 'process.poll.return_value': 1})
        self.assertEqual((None, None, None, None, '표시를 못 봄'), channel.read_window(load, 0, 10))
        load = mock.Mock(**{'main_started.return_value': time.time()})
        with mock.patch.object(channel, 'scrape', side_effect=OSError), mock.patch.object(channel.time, 'sleep'):
            _, window, before, after, reason = channel.read_window(load, 0, 0)
        self.assertEqual((2, None, None, '수집 실패'), (len(window), before, after, reason))

    def test_incomplete_or_shrunken_buckets_give_no_percentile(self):
        inf = float('inf')
        before = {0.01: 1.0, 0.1: 2.0, inf: 2.0}
        after = {0.01: 11.0, 0.1: 12.0, inf: 12.0}
        self.assertIsNone(channel.bucket_reason(before, after))
        broken = (({}, after), (before, {}), ({0.01: 1.0, inf: 2.0}, after), (before, {0.01: 11.0, inf: 12.0}),
                  ({0.01: 1.0, 0.1: 2.0}, {0.01: 11.0, 0.1: 12.0}), ({inf: 1.0}, {inf: 5.0}),
                  # 앱이 다시 떠 누적 수가 줄었다
                  (after, before), ({0.01: 5.0, 0.1: 5.0, inf: 5.0}, {0.01: 4.0, 0.1: 20.0, inf: 20.0}))
        for start, end in broken:
            self.assertEqual('버킷이 온전하지 않음', channel.bucket_reason(start, end), (start, end))
            self.assertIsNone(channel.added_percentile_ms(start, end, 0.95), (start, end))
        self.assertEqual('늘어난 것이 없음', channel.bucket_reason(before, before))

    def test_a_channel_that_got_no_answer_invalidates_the_run(self):
        # 코드 0은 전송에 실패한 것이라 응답이 아니다
        self.assertIn('응답이 없', self.problem(pos={'responses': {'0:NONE': 5}}))
        self.assertIn('응답이 없', self.problem(online={'responses': {'0:NONE': 10}}, failed={'ONLINE': 0, 'POS': 0}))
        # 일부만 실패한 것은 과부하의 결과다. 끝나지 않은 요청의 비교에는 0:NONE도 넣는다
        self.assertIsNone(self.problem(pos={'responses': {'201:PAID': 4, '0:NONE': 1}}))
        self.assertIn('끝나지 않은', self.problem(pos={'responses': {'201:PAID': 3, '0:NONE': 1}}))

    def test_buckets_that_contradict_each_other_give_no_percentile(self):
        inf = float('inf')
        zero = {0.01: 0.0, 0.1: 0.0, 1.0: 0.0, inf: 0.0}
        start, end = {0.01: 0.0, 0.1: 100.0, inf: 100.0}, {0.01: 100.0, 0.1: 150.0, inf: 150.0}
        self.assertEqual('버킷이 온전하지 않음', channel.bucket_reason(start, end))
        self.assertIsNone(channel.added_percentile_ms(start, end, 0.95))
        # 전체와 구간별 건수를 따로 더하므로 부하 중의 작은 역전은 정상이다. 1000건 중 2건
        before = {0.01: 0.0, 0.1: 0.0, inf: 0.0}
        after = {0.01: 500.0, 0.1: 1000.0, inf: 998.0}
        self.assertIsNone(channel.bucket_reason(before, after))
        self.assertAlmostEqual(90.658, channel.added_percentile_ms(before, after, 0.95), places=2)
        # 가운데 구간의 작은 역전. 역전한 경계가 기준 순위 앞이어도 0으로 나누거나 음수를 내지 않는다
        self.assertAlmostEqual(910.891, channel.added_percentile_ms(
            zero, {0.01: 500.0, 0.1: 495.0, 1.0: 1000.0, inf: 1000.0}, 0.95), places=2)
        # 늘어난 전체의 1%까지는 받고 넘으면 버린다
        self.assertIsNone(channel.bucket_reason(zero, {0.01: 500.0, 0.1: 490.0, 1.0: 1000.0, inf: 1000.0}))
        self.assertEqual('버킷이 온전하지 않음', channel.bucket_reason(
            zero, {0.01: 500.0, 0.1: 489.0, 1.0: 1000.0, inf: 1000.0}))

    def test_reaching_the_seeded_orders_is_rejected(self):
        # k6는 도착률 × 길이보다 한 건 더 보낼 수 있다
        def parse(*extra):
            return bench.parse(['channel', '--jar', 'x', '--label', 'x', '--reserved', '0', *extra])

        def rejected(*extra):
            errors = io.StringIO()
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(errors):
                parse(*extra)
            return errors.getvalue()

        for option in ('--seconds', '--warm'):
            self.assertIn('온라인', rejected('--online', '500', '--pos', '0', option, '200'))
            parse('--online', '500', '--pos', '0', option, '199')
        # 매장 한도만 넘기려면 상수를 바꿔 끼워야 한다. 본 구간 15초의 매장 요청은 75건이다
        with mock.patch.object(environment, 'POS_ORDERS', 150):
            self.assertIn('매장', rejected('--online', '100', '--pos', '5', '--seconds', '15'))
        with mock.patch.object(environment, 'POS_ORDERS', 152):
            parse('--online', '100', '--pos', '5', '--seconds', '15')

    def test_a_negative_warm_up_is_rejected(self):
        argv = ['channel', '--jar', 'x', '--label', 'x', '--online', '100', '--pos', '0', '--reserved', '0']
        self.assertEqual(0, bench.parse([*argv, '--warm', '0']).warm)
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            bench.parse([*argv, '--warm', '-1'])

    def test_low_online_rates_are_accepted(self):
        for rate in (50, 150):
            args = bench.parse(['channel', '--jar', 'x', '--label', 'x', '--online', str(rate), '--pos', '0',
                                '--reserved', '0'])
            self.assertEqual(rate, args.online)

    def test_the_provider_delay_is_100_or_300(self):
        argv = ['channel', '--jar', 'x', '--label', 'x', '--online', '100', '--pos', '0', '--reserved', '0']
        self.assertEqual(100, bench.parse(argv).delay)
        self.assertEqual(300, bench.parse([*argv, '--delay', '300']).delay)
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            bench.parse([*argv, '--delay', '200'])

    def test_the_load_always_tells_k6_the_provider_delay(self):
        # 다른 명령은 delay를 주지 않고 Load를 만든다
        self.assertEqual('100', environment.Load('x', 10, 1).env['DELAY'])
        self.assertEqual('300', environment.Load('x', 10, 1, delay=300).env['DELAY'])

    def test_a_reason_from_both_channels_names_no_channel(self):
        for load in ({'dropped': 1}, {'k6_exit_code': 99}):
            self.assertNotRegex(self.problem(load=load), 'ONLINE|POS')
        self.assertTrue(self.problem(pos={'started': 6}).startswith('POS: '))


class ChannelRunTest(unittest.TestCase):
    """run()의 조립. 앱의 지표, k6, DB, Prometheus만 바꿔 끼운다."""

    @staticmethod
    def scraped(available, acquired):
        return ''.join(f'payment_gateway_bulkhead_online_available{{provider="{p}"}} {available}\n' for p in 'AB') \
            + ''.join(f'hikaricp_connections_acquire_seconds_bucket{{pool="p",le="{le}"}} {acquired}\n'
                      for le in ('0.01', '+Inf'))

    def run_channel(self, pos, available=16, extra_argv=()):
        def counter(count):
            return {'values': {'count': count}}

        metrics = {'resp_201_PAID': counter(9), 'resp_201_FAILED': counter(1), 'started': counter(10)}
        rows = [['ONLINE', 'PAID', '1', '0', '9'], ['ONLINE', 'FAILED', '2', '2', '1']]
        if pos:
            metrics.update(pos_resp_201_PAID=counter(4), pos_resp_201_FAILED=counter(1), pos_started=counter(5))
            rows += [['POS', 'PAID', '1', '0', '4'], ['POS', 'FAILED', '1', '1', '1']]
        load = mock.MagicMock(**{'main_started.return_value': time.time(), 'summary.return_value': {'metrics': metrics},
                                 'process.returncode': 0, 'interrupted': False})
        load.__enter__.return_value = load
        calls = []
        texts = iter([self.scraped(available, 0), self.scraped(available, 0), self.scraped(available, 100)])

        def scrape():
            calls.append('scrape')
            return next(texts)

        def sql(text):
            return {channel.PAYMENTS_SQL: rows, channel.REJECTED_SQL: [['ONLINE', 'A', '2']]}[text]

        args = bench.parse(['channel', '--jar', 'x', '--label', 'unit', '--online', '100', '--pos', str(pos),
                            '--reserved', '4', '--seconds', '1', '--warm', '0', *extra_argv])
        with mock.patch.object(channel, 'scrape', side_effect=scrape), \
                mock.patch.object(channel.time, 'sleep'), \
                mock.patch.object(channel, 'pending_max', return_value=3.0), \
                mock.patch.object(environment, 'sql', side_effect=sql), \
                mock.patch.object(environment, 'Load',
                                  side_effect=lambda *a, **k: calls.append(('Load', a, k)) or load):
            try:
                return channel.run(args, None, None), calls
            except SystemExit:
                return None, calls

    def test_the_result_is_assembled_per_channel(self):
        for pos, names in ((5, {'ONLINE', 'POS'}), (0, {'ONLINE'})):
            (extra, verdict, ids), calls = self.run_channel(pos)
            self.assertEqual({'valid': True, 'passed': True, 'invalid_reason': None}, verdict, pos)
            self.assertIsNone(ids)
            self.assertEqual({'load', 'limit_failures', 'connection_acquire_p95_ms', 'connection_acquire_reason',
                              'connection_pending_max', 'connection_window', 'reserved'}, set(extra))
            self.assertEqual({'online', 'pos', 'dropped', 'k6_exit_code', 'interrupted'}, set(extra['load']))
            self.assertEqual(pos == 0, extra['load']['pos'] is None)
            self.assertEqual(names, set(extra['limit_failures']))
            self.assertEqual(0.1, extra['limit_failures']['ONLINE']['limited_ratio'])
            if pos:
                self.assertEqual(0.2, extra['limit_failures']['POS']['limited_ratio'])
            self.assertAlmostEqual(9.5, extra['connection_acquire_p95_ms'])
            self.assertEqual((None, 3.0, 4, 2), (extra['connection_acquire_reason'], extra['connection_pending_max'],
                                                 extra['reserved'], len(extra['connection_window'])))
            # 매장 몫을 확인한 수집이 부하 시작보다 앞선다
            self.assertEqual('scrape', calls[0])
            _, args, kwargs = calls[1]
            self.assertEqual((('unit', 100, 1, 0), {'pos_rate': pos, 'mark': True}), (args, kwargs))

    def test_the_provider_delay_reaches_the_load(self):
        _, calls = self.run_channel(5, extra_argv=('--delay', '300'))
        self.assertEqual(300, calls[1][2]['delay'])

    def test_no_load_is_started_when_the_reservation_did_not_take_effect(self):
        result, calls = self.run_channel(5, available=20)
        self.assertIsNone(result)
        self.assertEqual(['scrape'], calls)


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


class PauseTest(unittest.TestCase):
    def test_failed_unpause_does_not_hide_the_pause_failure(self):
        calls = []

        def compose(*args):
            calls.append(args[0])
            raise SystemExit(f'{args[0]} 실패')

        with mock.patch.object(environment, 'compose', side_effect=compose), \
                contextlib.redirect_stderr(io.StringIO()), \
                self.assertRaisesRegex(SystemExit, '^pause 실패'):
            with faults.fault('paused', None):
                self.fail('장애를 걸지 못했으면 본문이 돌면 안 된다')
        self.assertEqual(['pause', 'unpause'], calls)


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


class OrderProxyTest(unittest.TestCase):
    """OrderProxy.java를 가짜 주문 서비스 앞에 띄운다. java 21이 필요하다."""

    DELAY_MILLIS = 300

    def test_it_delays_the_answer_forwards_the_headers_and_logs_each_value_as_it_appears(self):
        seen = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers['Content-Length']))
                seen.append((self.path, self.headers['Content-Type'], self.headers['X-Service-Token'], body))
                self.send_response(409)
                self.send_header('Content-Length', '0')
                self.end_headers()

            def log_message(self, *args):
                pass

        target = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=target.serve_forever, daemon=True).start()
        self.addCleanup(target.server_close)
        self.addCleanup(target.shutdown)
        with tempfile.TemporaryDirectory() as tmp:
            log = pathlib.Path(tmp) / 'proxy.log'
            with order_outbox.OrderProxy(0, f'http://127.0.0.1:{target.server_port}', self.DELAY_MILLIS, log) as proxy:
                request = urllib.request.Request(
                    f'http://127.0.0.1:{proxy.port}/v1/payment-events', data=b'{"eventId":"e-1","type":"X"}',
                    headers={'Content-Type': 'application/json', 'X-Service-Token': 'secret'})
                started = time.time()
                with self.assertRaises(urllib.error.HTTPError) as raised:
                    urllib.request.urlopen(request, timeout=10)
                self.assertGreaterEqual(time.time() - started, self.DELAY_MILLIS / 1000)
                self.assertEqual(409, raised.exception.code)
                time.sleep(0.2)
            lines = order_outbox.read_proxy_log(log)
        self.assertEqual([('/v1/payment-events', 'application/json', 'secret', b'{"eventId":"e-1","type":"X"}')], seen)
        self.assertEqual([['eventId', 'receivedAt', 'request'], ['answeredAt', 'eventId', 'request', 'status'],
                          ['eventId', 'request', 'returnedAt']], [sorted(line) for line in lines])
        received, answered, returned = lines
        self.assertEqual(('e-1', 409), (received['eventId'], answered['status']))
        self.assertLessEqual(abs(received['receivedAt'] / 1e6 - started), 2)
        self.assertGreaterEqual(returned['returnedAt'] - answered['answeredAt'], self.DELAY_MILLIS * 1000)


if __name__ == '__main__':
    unittest.main()

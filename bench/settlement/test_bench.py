"""측정 도구의 순수 함수 단위 테스트. Docker 없이 돈다: cd bench/settlement && python3 -m unittest -v"""
import contextlib
import io
import json
import pathlib
import tempfile
import unittest
from datetime import datetime
from unittest import mock

import bench
import compare
import environment
import stages


def kst(hour, minute):
    return datetime(2026, 12, 26, hour, minute, tzinfo=environment.KST)


class TimeRuleTest(unittest.TestCase):

    def test_refuses_near_midnight(self):
        self.assertTrue(environment.can_start(kst(20, 59)))
        self.assertFalse(environment.can_start(kst(21, 1)))

    def test_dump_is_bound_to_its_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            dumps = pathlib.Path(tmp)
            (dumps / 'normal-10-after.sql').write_text('')
            (dumps / 'normal-10-after.json').write_text(json.dumps({'made': '2026-12-25', 'day': '2026-12-24'}))
            with mock.patch.object(environment, 'DUMPS', dumps), \
                    mock.patch.object(environment, 'mysql_load') as load:
                with self.assertRaises(SystemExit):
                    environment.restore('normal-10-after', now=kst(10, 0))
                load.assert_not_called()


class LeaseGapTest(unittest.TestCase):

    def test_lease_gap_adds_observation_error(self):
        self.assertAlmostEqual(1.7 + 0.7, stages.lease_gap([0, 0.5, 1.2, 1.7], [0, 1.7]))


class NormalizeTest(unittest.TestCase):

    IDS = {
        'TXREC': {7: 'A/AUTH/tx1'},
        'ACQREC_ID': {8: 'A/acq1'},
        'PAYOUT_ID': {9: 'A/pg1'},
        'IMPORT_FILE': {10: 'TRANSACTIONS/A/2026-12-25/hash'},
        'CLOSURE': {11: 'DEPOSIT/PAYOUT:A:pg1/NOT_DEPOSITED'},
    }

    def test_normalize_replaces_ids(self):
        replaced = {
            'TXREC:7': 'TXREC:A/AUTH/tx1',
            'ACQREC_ID:8': 'ACQREC_ID:A/acq1',
            'PAYOUT_ID:9': 'PAYOUT_ID:A/pg1',
            'IMPORT_FILE:10': 'IMPORT_FILE:TRANSACTIONS/A/2026-12-25/hash',
            'CLOSURE:11': 'CLOSURE:DEPOSIT/PAYOUT:A:pg1/NOT_DEPOSITED',
            'SRC:TRANSACTIONS:B:AUTH:tx9:10:3': 'SRC:TRANSACTIONS:B:AUTH:tx9:TRANSACTIONS/A/2026-12-25/hash:3',
        }
        for ref, expected in replaced.items():
            self.assertEqual(expected, compare.normalize_ref(ref, self.IDS), ref)
        for ref in ('ENTRY:5', 'ACQREQ:ACQ-5', 'AUTH:A:r1', 'CANCEL:A:r2', 'ACQREC:A:acq1', 'PAYOUT:A:pg1',
                    'DEPOSIT:BANK-001:t1', 'FILE:PAYOUTS:A:2026-12-25'):
            self.assertEqual(ref, compare.normalize_ref(ref, self.IDS), ref)
        self.assertIsNone(compare.normalize_ref(None, self.IDS))
        with self.assertRaises(ValueError):
            compare.normalize_ref('WHAT:1', self.IDS)


class ExpectationTest(unittest.TestCase):

    def test_mismatch_expectation(self):
        expected = compare.expected_issues('mismatch', 100000)
        self.assertEqual(2503, sum(expected.values()))
        self.assertEqual({
            ('EXTERNAL_MISSING', 'OPEN'): 500,
            ('INTERNAL_MISSING', 'OPEN'): 500,
            ('ACQUISITION_AMOUNT_MISMATCH', 'OPEN'): 500,
            ('PAYOUT_GROSS_MISMATCH', 'OPEN'): 1,
            ('NOT_ACQUIRED', 'WAITING'): 500,
            ('DUPLICATE_ACQUISITION', 'OPEN'): 500,
            ('NOT_DEPOSITED', 'WAITING'): 2,
        }, expected)


class DumpTest(unittest.TestCase):

    def test_failed_dump_is_gone(self):
        for failure in (mock.Mock(returncode=1), KeyboardInterrupt()):
            with tempfile.TemporaryDirectory() as tmp:
                dumps = pathlib.Path(tmp)
                (dumps / 'normal-10-after.sql').write_text('옛 덤프')
                (dumps / 'normal-10-after.json').write_text(json.dumps({'made': '2026-12-26'}))
                day = mock.Mock(started='2026-12-26', business_date='2026-12-25')
                with mock.patch.object(environment, 'DUMPS', dumps), \
                        mock.patch.object(environment, 'mysql_command', return_value=['mysqldump']), \
                        mock.patch.object(environment.subprocess, 'run', side_effect=[failure]):
                    with self.assertRaises((SystemExit, KeyboardInterrupt)):
                        environment.dump('normal-10-after', day)
                    with self.assertRaises(SystemExit):
                        environment.dump_info('normal-10-after', now=kst(10, 0))
                self.assertEqual([], list(dumps.iterdir()))

    def test_mismatch_inherits_fast(self):
        args = bench.parser().parse_args(['prepare', 'mismatch', '--rows', '400', '--jar', 'x.jar'])
        with mock.patch.object(environment, 'restore', return_value={'fast': True}), \
                mock.patch.object(environment, 'discard_dump'), \
                mock.patch.object(environment, 'analyze'), \
                mock.patch.object(environment, 'dump') as dump, \
                mock.patch.object(bench.seed, 'break_provider_b'):
            bench.prepare(args, mock.Mock())
        self.assertTrue(dump.call_args.kwargs['fast'])


class OutputTest(unittest.TestCase):
    """실패한 측정은 비교에 쓸 수 있는 캡처와 결과를 남기지 않는다."""

    ARGS = ['replay', 'normal', '--rows', '400', '--jar', 'x.jar', '--label', 'old']

    @contextlib.contextmanager
    def outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            captures, results = pathlib.Path(tmp, 'captures'), pathlib.Path(tmp, 'results')
            for directory in (captures, results):
                directory.mkdir()
                (directory / 'old.json').write_text('{}')
            with mock.patch.object(compare, 'CAPTURES', captures), \
                    mock.patch.object(stages, 'RESULTS', results), \
                    mock.patch.object(environment, 'lock'), \
                    mock.patch.object(environment, 'Day'):
                yield [captures / 'old.json', results / 'old.json']

    def test_failed_command_leaves_no_old_capture(self):
        with self.outputs() as files, \
                mock.patch.dict(bench.MEASUREMENTS, replay=mock.Mock(side_effect=SystemExit('실패'))):
            with self.assertRaises(SystemExit):
                bench.main(self.ARGS)
            self.assertEqual([False, False], [file.exists() for file in files])

    def test_date_change_leaves_no_capture(self):
        with self.outputs() as files:
            def measured(args, day):
                for file in files:
                    file.write_text('{}')
                day.check.side_effect = SystemExit('날짜')
                return 0

            with mock.patch.dict(bench.MEASUREMENTS, replay=measured), self.assertRaises(SystemExit):
                bench.main(self.ARGS)
            self.assertEqual([False, False], [file.exists() for file in files])

    def test_failed_audit_leaves_no_capture(self):
        with self.outputs() as files, \
                mock.patch.object(environment, 'restore', return_value={'day': 'd', 'fast': False}), \
                mock.patch.object(environment, 'App'), \
                mock.patch.object(environment, 'describe'), \
                mock.patch.object(stages, 'replay', return_value=[]), \
                mock.patch.object(compare, 'audit', return_value=['어긋남']), \
                mock.patch.object(compare, 'save') as save, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, bench.main(self.ARGS))
            save.assert_not_called()
            self.assertEqual([False, False], [file.exists() for file in files])


class CompareTest(unittest.TestCase):

    def test_compare_reports_changed_line_order(self):
        def line(external_id):
            return {'source_ref': 'PAYOUT:A:g', 'external_acquisition_id': external_id}

        def differences(order):
            return compare.differences({'tables': {'settlement_item_line': compare.line_table([line('1'), line('2')])}},
                                       {'tables': {'settlement_item_line': compare.line_table(order)}})

        self.assertEqual([], differences([line('1'), line('2')]))
        found = differences([line('2'), line('1')])
        self.assertEqual(2, len(found))
        self.assertIn('line_order', found[0])

    def test_compare_reports_changed_record_order(self):
        def records(order):
            items = [{'import_file_id': 'file', 'external_acquisition_id': external_id} for external_id in order]
            numbered = compare.number_within(items, 'import_file_id', 'record_order')
            return {'tables': {'acquisition_record': compare.keyed(numbered, lambda r: r['external_acquisition_id'])}}

        self.assertEqual([], compare.differences(records(['1', '2']), records(['1', '2'])))
        found = compare.differences(records(['1', '2']), records(['2', '1']))
        self.assertEqual(2, len(found))
        self.assertIn('record_order', found[0])

    def test_compare_refuses_other_input(self):
        meta = {'input': 'normal', 'rows': 4000, 'day': '2026-12-25'}
        for key, other in (('input', 'two-day'), ('rows', 400), ('day', '2026-12-24')):
            with tempfile.TemporaryDirectory() as tmp:
                captures = pathlib.Path(tmp)
                (captures / 'left.json').write_text(json.dumps({'meta': meta, 'tables': {}}))
                (captures / 'right.json').write_text(json.dumps({'meta': dict(meta, **{key: other}), 'tables': {}}))
                output = io.StringIO()
                with mock.patch.object(compare, 'CAPTURES', captures), contextlib.redirect_stdout(output):
                    code = bench.main(['compare', 'left', 'right'])
            self.assertEqual(1, code, key)
            self.assertIn(key, output.getvalue())
            self.assertNotIn('차이 없음', output.getvalue())

    def test_compare_reports_first_difference(self):
        def capture(amount):
            return {'tables': {'reconciliation_issue': {'ACQUISITION/ENTRY:3/NOT_ACQUIRED': {'actual_amount': amount}}}}

        with tempfile.TemporaryDirectory() as tmp:
            captures = pathlib.Path(tmp)
            (captures / 'left.json').write_text(json.dumps(capture('100')))
            (captures / 'right.json').write_text(json.dumps(capture('101')))
            output = io.StringIO()
            with mock.patch.object(compare, 'CAPTURES', captures), contextlib.redirect_stdout(output):
                code = bench.main(['compare', 'left', 'right'])
        self.assertEqual(1, code)
        self.assertIn('reconciliation_issue', output.getvalue())
        self.assertIn('ACQUISITION/ENTRY:3/NOT_ACQUIRED', output.getvalue())


if __name__ == '__main__':
    unittest.main()

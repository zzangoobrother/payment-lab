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


class CompareTest(unittest.TestCase):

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

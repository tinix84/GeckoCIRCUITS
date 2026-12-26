import contextlib
from hashlib import sha256
import io
import json
import math
from unittest import TestCase
from unittest.mock import patch

from transient_compare import compare, compare_cycles, main


class TransientComparatorTest(TestCase):
    def check(self, reference, candidate, **overrides):
        policy = dict(start=0, stop=10, ts=1, atol=0)
        policy.update(overrides)
        return compare(reference, candidate, **policy)

    def test_identical_linear_signals_on_adaptive_grids(self):
        result = self.check([(-1, -1), (1, 1), (11, 11)], [(0, 0), (3, 3), (10, 10)])
        self.assertTrue(result['passed'])
        self.assertEqual(result['scale_origin'], 'reference_peak')
        self.assertEqual(result['input_extents']['reference'], [-1, 11])
        self.assertEqual(result['union_knot_count'], 4)
        self.assertEqual([row['evaluated'] for row in result['sliding']], [5, 1])

    def test_piecewise_linear_integrals_are_time_weighted(self):
        result = self.check([(0, 0), (10, 0)], [(0, 0), (1, 1), (2, 0), (10, 0)])
        self.assertFalse(result['passed'])
        self.assertEqual(result['peak']['error'], 1)
        self.assertAlmostEqual(result['full']['average']['error'], .1)
        self.assertAlmostEqual(result['full']['waveform_rmse']['error'], math.sqrt(1 / 15))
        self.assertAlmostEqual(result['sliding'][0]['worst']['rms_value']['error'], math.sqrt(1 / 3))
        self.assertEqual(result['sliding'][0]['worst']['average']['error'], .5)

    def test_dc_bias_can_fail_only_average(self):
        result = self.check([(0, 100), (10, 100)], [(0, 101.5), (10, 101.5)])
        self.assertFalse(result['passed'])
        self.assertTrue(result['peak']['passed'])
        for row in [result['full'], *(item['worst'] for item in result['sliding'])]:
            self.assertFalse(row['average']['passed'])
            self.assertTrue(row['waveform_rmse']['passed'])
        self.assertTrue(result['sliding'][0]['worst']['rms_value']['passed'])

    def test_signed_waveform_and_phase_are_preserved(self):
        ref = [(0, 1), (2, -1), (4, 1), (6, -1), (8, 1), (10, -1)]
        result = self.check(ref, [(t, -v) for t, v in ref], scale=1000)
        self.assertTrue(result['peak']['passed'])
        self.assertTrue(result['full']['average']['passed'])
        self.assertFalse(result['full']['waveform_rmse']['passed'])
        self.assertTrue(result['sliding'][0]['worst']['rms_value']['passed'])

    def test_peak_scale_and_absolute_floor_are_explicit(self):
        ref = [(0, 0), (10, 0)]
        cand = [(0, .01), (10, .01)]
        self.assertFalse(self.check(ref, cand, scale=0)['passed'])
        self.assertTrue(self.check(ref, cand, scale=0, atol=.01)['passed'])

    def test_large_startup_cannot_erase_quiet_tail_error(self):
        result = self.check([(0, 1e100), (1, 1), (10, 1)], [(0, 1e100), (1, 1), (10, 1.04)])
        last = result['sliding'][0]['worst']['waveform_rmse']
        self.assertFalse(last['passed'])
        self.assertEqual(last['stop'], 10)
        self.assertAlmostEqual(last['limit'], .03)
        self.assertEqual(last['reference_scale'], 1)
        self.assertEqual(last['relative_fraction'], .03)
        self.assertGreater(last['error'], .03)

    def test_missing_samples_or_coverage_fail_closed(self):
        ref = [(0, 1), (10, 1)]
        for invalid in ([(1, 1), (10, 1)], [(0, 1), (9.99, 1)], [(0, 1), (0, 1), (10, 1)],
                        [(0, 1), (6, 1), (5, 1), (10, 1)], [(0, 1)], [(0, 1), (10, math.inf)],
                        [(0, 1), (math.nan, 1), (10, 1)]):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                self.check(ref, invalid)
        with self.assertRaisesRegex(ValueError, 'both Ts and 10 Ts'):
            self.check(ref, ref, stop=9.99)

    def test_shifted_knot_and_fixed_tail_starts_are_evaluated(self):
        ref = [(0, 1), (10, 1)]
        result = self.check(ref, [(0, 1), (9.25, 1), (9.75, 2), (10, 1)])
        self.assertEqual(result['sliding'][0]['evaluated'], 4)
        self.assertEqual(result['sliding'][0]['worst']['average']['start'], 9)

    def test_literal_time_shift_does_not_align_traces(self):
        reference = [(0, 0), (2, 1), (3, 0), (10, 0)]
        shifted = [(0, 0), (3, 1), (4, 0), (10, 0)]
        result = self.check(reference, shifted)
        self.assertEqual(result['peak']['error'], 1)
        self.assertFalse(result['full']['waveform_rmse']['passed'])

    def edges(self, candidate, reference=((0, 0), (4, 0), (4.001, 5), (7, 5), (7.001, 0), (10, 0)), **overrides):
        return self.check(reference, candidate, **dict(policy='transient-windowed-v3', edge_tolerance=.1, atol=.01) | overrides)

    def test_an_edge_can_move_within_the_tolerance_only(self):
        pulse = lambda rise, fall, top=5: [(0, 0), (rise, 0), (rise + .001, top), (fall, top), (fall + .001, 0), (10, 0)]
        near = self.edges(pulse(4.005, 6.995))
        self.assertLessEqual(near['peak']['error'], 1e-9)
        self.assertLessEqual(near['full']['waveform_rmse']['error'], 1e-6)
        self.assertEqual((near['edges']['found'], near['edges']['missing']), (2, []))
        self.assertAlmostEqual(near['edges']['worst']['error'], .005)
        for name in ('average', 'rms_value', 'waveform_rmse'):  # Windows that start at the low level near an edge.
            self.assertLessEqual(near['sliding'][0]['worst'][name]['error'], 1e-6)
        self.assertTrue(near['passed'])
        self.assertFalse(self.edges(pulse(4, 7, top=5.1))['full']['average']['passed'])
        late = self.edges(pulse(4.2, 7))
        self.assertFalse(late['edges']['passed'])
        self.assertEqual(len(late['edges']['missing']), 1)
        self.assertEqual(late['peak']['error'], 5)
        self.assertFalse(self.edges(pulse(4, 7, top=5.6))['peak']['passed'])
        self.assertFalse(self.edges([(0, 0), (10, 0)])['passed'])

    def test_a_spike_or_a_slow_change_is_not_an_edge(self):
        flat = [(0, 1), (10, 1)]
        spike = [(0, 1), (5, 1), (5.01, 5), (5.02, 1), (10, 1)]
        for reference, candidate in ((spike, flat), (flat, spike)):
            result = self.edges(candidate, reference)
            self.assertEqual(result['edges']['found'], 0)
            self.assertFalse(result['peak']['passed'])
        ramp = [(0, 0), (4, 0), (4.5, 5), (10, 5)]
        self.assertEqual(self.edges(ramp, ramp)['edges']['found'], 0)

    def test_an_overshoot_belongs_to_its_edge(self):
        reference = [(0, 0), (4, 0), (4.001, 8), (4.003, 5), (10, 5)]
        result = self.edges([(0, 0), (4, 0), (4.001, 5), (10, 5)], reference)
        self.assertEqual((result['edges']['found'], result['edges']['missing']), (1, []))
        self.assertTrue(result['peak']['passed'])

    def test_policy_v3_scales_a_quiet_window_with_the_signal_peak(self):
        # The signal is 10 at first and then almost zero. The least limits are 1% and 3% of half the peak.
        reference = [(0, 10), (2, 10), (4, 0), (10, 0)]
        quiet = lambda error: [(0, 10), (2, 10), (4, 0), (5, 0), (6, error), (10, error)]
        for error, average, rmse in ((.04, True, True), (.06, False, True), (.2, False, False)):
            with self.subTest(error):
                worst = self.edges(quiet(error), reference)['sliding'][0]['worst']
                self.assertEqual((worst['average']['passed'], worst['waveform_rmse']['passed']), (average, rmse))
                self.assertAlmostEqual(worst['average']['limit'], .05)
        strict = self.edges(quiet(.04), reference, policy='transient-windowed-v2', edge_tolerance=None)
        self.assertFalse(strict['sliding'][0]['worst']['average']['passed'])
        # A loud window keeps its own RMS.
        loud = self.edges([(0, 10.09), (10, 10.09)], [(0, 10), (10, 10)])
        self.assertAlmostEqual(loud['sliding'][0]['worst']['average']['limit'], .1)

    def test_cycles_compare_period_and_amplitude_and_not_the_phase(self):
        def wave(period, low=0, high=5, stop=100, spike=0):
            points = [(0, -50), (.01, low)]
            for n in range(int(stop / period) + 1):
                at = n * period + .1
                points += [(at, low), (at + .01, high), (at + .4, high), (at + .4002, high + spike), (at + .4004, high), (at + .41, low)]
            return points
        check = lambda candidate: compare_cycles(wave(1), candidate, start=0, stop=100, ts=1, atol=1e-6)
        slow = check(wave(1.005))
        self.assertTrue(slow['passed'])
        self.assertAlmostEqual(slow['checks']['period']['error'], .005)
        self.assertFalse(self.check(wave(1.005), wave(1), stop=100)['passed'])
        self.assertTrue(check(wave(1, spike=3))['passed'])
        for name, candidate in (('period', wave(1.02)), ('count', wave(1.02)), ('high_level', wave(1, high=5.2)),
                                ('low_level', wave(1, low=.2))):
            with self.subTest(name):
                self.assertFalse(check(candidate)['checks'][name]['passed'])
        self.assertFalse(check([(0, 0), (100, 0)])['passed'])

    def test_cycles_follow_a_frequency_that_changes_with_time(self):
        def wave(error):
            at, points = 0, [(0, 0)]
            while at < 101:
                period = (1 + at / 50) * (1 + error)
                points += [(at + .5 * period, 5), (at + period, 0)]
                at += period
            return points
        self.assertTrue(compare_cycles(wave(0), wave(.004), start=0, stop=100, ts=1, atol=1e-6)['passed'])
        self.assertFalse(compare_cycles(wave(0), wave(.03), start=0, stop=100, ts=1, atol=1e-6)['passed'])

    def test_only_policy_v3_takes_an_edge_tolerance(self):
        flat = [(0, 1), (10, 1)]
        for overrides in (dict(edge_tolerance=None), dict(edge_tolerance=0), dict(edge_tolerance=.2), dict(policy='transient-windowed-v2')):
            with self.subTest(overrides), self.assertRaises(ValueError):
                self.edges(flat, flat, **overrides)

    def run_cli(self, reference, candidate, policy=None):
        if policy is None:
            policy = b'{"start":0,"stop":10,"ts":1,"signals":[{"name":"V(out)","unit":"V","atol":0},{"name":"I(V1)","unit":"A","atol":0}]}'
        args = ['ref.csv', 'cand.csv', '--manifest', 'manifest.json']
        output = io.StringIO()
        files = [io.BytesIO(data) for data in (policy, reference, candidate)]
        with patch('builtins.open', side_effect=files), contextlib.redirect_stdout(output):
            status = main(args)
        return status, json.loads(output.getvalue())

    def test_cli_matches_declared_signals_by_name_and_unit(self):
        ref = b'time,V(out) [V],I(V1) [A]\n-1,1,-2\n10,1,-2\n'
        for value, status in ((-2, 0), (2, 1)):
            cand = f'time,I(V1) [A],V(out) [V]\n0,{value},1\n10,{value},1\n'.encode()
            actual, output = self.run_cli(ref, cand)
            self.assertEqual(actual, status)
            self.assertEqual(output['policy'], 'transient-windowed-v1')
            self.assertEqual(output['scope'], 'transient_metrics_only')
            self.assertEqual(output['required_interval'], [0, 10])
            self.assertTrue(output['startup_observed'])
            self.assertEqual(output['startup_samples'], {'reference': False, 'candidate': True})
            self.assertEqual(output['signals']['I(V1)']['unit'], 'A')
            self.assertEqual(output['inputs']['candidate']['sha256'], sha256(cand).hexdigest())

    def test_cli_rejects_missing_duplicate_extra_or_wrong_unit_signals(self):
        ref = b'time,V(out) [V],I(V1) [A]\n0,1,-2\n10,1,-2\n'
        for candidate in (b'time,V(out) [A],I(V1) [V]\n0,1,-2\n10,1,-2\n',
                          b'time,V(out) [V],V(out) [V]\n0,1,-2\n10,1,-2\n',
                          b'time,V(out) [V]\n0,1\n10,1\n',
                          b'time,V(out) [V],I(V1) [A],V(in) [V]\n0,1,-2,3\n10,1,-2,3\n',
                          b'time,V(out) [V],I(V1) [A]\n0,1\n10,1,-2\n',
                          b'time,V(out) [V],I(V1) [A]\n1,1,-2\n10,1,-2\n'):
            with self.subTest(candidate=candidate), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    self.run_cli(ref, candidate)
                self.assertEqual(error.exception.code, 2)

    def test_cli_rejects_late_policy_start_and_duplicate_manifest_keys(self):
        ref = b'time,V(out) [V]\n0,1\n10,1\n'
        for policy in (b'{"start":1,"stop":10,"ts":0.5,"signals":[{"name":"V(out)","unit":"V","atol":0}]}',
                       b'{"start":0,"start":0,"stop":10,"ts":1,"signals":[{"name":"V(out)","unit":"V","atol":0}]}'):
            with self.subTest(policy=policy), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    self.run_cli(ref, ref, policy)
                self.assertEqual(error.exception.code, 2)

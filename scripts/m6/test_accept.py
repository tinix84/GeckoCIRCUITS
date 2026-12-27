import gzip
import json
from pathlib import Path
import struct
from tempfile import TemporaryDirectory
import threading
import time
from unittest import TestCase, main
from unittest.mock import patch

import accept
from accept import (case_period, StageError, cause, edge_tolerance, fine_netlist, gecko_step, gecko_traces, label_nodes, read_gecko_signals,
                    read_transient_raw, score, score_transient, select, summarize, switching_period,
                    trace_key, transient_window)

FREQ = [10.0, 100.0, 1000.0]
REF = {'V(out)': [1 + 1j, 0.5 - 0.2j, 0.01j], 'I(R1)': [1e-3 + 0j, -2e-3j, 1e-6 + 1e-6j]}


def scaled(factor, name='V(out)'):
    return {trace_key(key): [value * (factor if key == name else 1) for value in values]
            for key, values in REF.items()}


class LeanProtocolComparatorTest(TestCase):
    """The comparator guarantees of #198, verified once instead of per case."""

    def test_identical_traces_pass(self):
        row, files, failure = score(FREQ, REF, FREQ, scaled(1))
        self.assertIsNone(failure)
        self.assertEqual((row['trace_count'], row['point_count']), (2, 3))
        self.assertEqual(set(files), {'manifest.json', 'reference.csv', 'candidate.csv', 'compare.json'})

    def test_two_percent_error_passes(self):
        row, _, failure = score(FREQ, REF, FREQ, scaled(1.02))
        self.assertIsNone(failure)
        self.assertEqual(row['worst_trace'], 'V(out)')
        self.assertAlmostEqual(row['worst_ratio'], 2 / 3)

    def test_four_percent_error_fails(self):
        row, _, failure = score(FREQ, REF, FREQ, scaled(1.04))
        self.assertIn('1 of 2 traces exceed 3%', failure)
        self.assertEqual(row['failing_traces'], ['V(out)'])
        self.assertAlmostEqual(row['worst_ratio'], 4 / 3)

    def test_sign_reversed_trace_fails(self):
        row, _, failure = score(FREQ, REF, FREQ, scaled(-1, 'I(R1)'))
        self.assertIsNotNone(failure)
        self.assertEqual(row['failing_traces'], ['I(R1)'])

    def test_trace_missing_in_gecko_fails(self):
        candidate = scaled(1)
        del candidate['i(r1)']
        row, _, failure = score(FREQ, REF, FREQ, candidate)
        self.assertEqual(failure, 'Gecko lacks 1 LTspice traces: I(R1)')
        self.assertEqual(row['trace_count'], 1)

    def test_ltspice_internal_nodes_are_listed_not_compared(self):
        reference = dict(REF, **{'V(x1:n001)': [1j] * 3, 'I(X1:R5)': [1j] * 3})
        row, _, failure = score(FREQ, reference, FREQ, scaled(1))
        self.assertIsNone(failure)
        self.assertEqual(row['ltspice_only_internal'], ['I(X1:R5)', 'V(x1:n001)'])
        port = dict(REF, **{'Ix(x1:OUT)': [1j] * 3})
        self.assertIn('Ix(x1:OUT)', score(FREQ, port, FREQ, scaled(1))[2])

    def test_unresolvable_capacitor_current_gets_the_reference_rounding_step(self):
        # 1 kF between two 1 V nodes: the reference rounds I(C1) and I(V2) to a grid of w * C * ulp(1 V).
        netlist = 'C1 a b 1k\nV2 b 0 AC 1\nR1 a 0 1\n'
        step = 2 * 3.141592653589793 * 1e3 * 1e3 * 2.220446049250313e-16
        reference = {'V(a)': [1 + 0j] * 3, 'V(b)': [1 + 0j] * 3, 'I(C1)': [1e-9 + 0j] * 3,
                     'I(V2)': [1e-9 + 0j] * 3, 'I(R1)': [1e-9 + 0j] * 3}
        gecko = lambda error: {trace_key(name): [value + (error * f / 1e3 if name[0] == 'I' else 0)
                                                  for f, value in zip(FREQ, values)]
                               for name, values in reference.items()}
        row, _, failure = score(FREQ, reference, FREQ, gecko(0))
        self.assertIsNone(failure)
        row, _, failure = score(FREQ, reference, FREQ, gecko(3 * step * 1j), netlist)
        self.assertEqual(row['failing_traces'], ['I(R1)'])
        self.assertEqual(row['reference_unresolved'], {'I(C1)': 3, 'I(V2)': 3})
        self.assertEqual(score(FREQ, reference, FREQ, gecko(5 * step * 1j), netlist)[0]['failing_traces'],
                         ['I(C1)', 'I(R1)', 'I(V2)'])
        self.assertEqual(len(score(FREQ, reference, FREQ, gecko(3 * step * 1j))[0]['failing_traces']), 3)

    def test_frequency_grid_must_match(self):
        with self.assertRaisesRegex(Exception, 'frequency grid differs'):
            score(FREQ, REF, [10.0, 100.0, 1000.001], scaled(1))

    def test_a_long_ltspice_grid_can_hold_accumulated_rounding(self):
        points, wave = range(50001), [1 + 0j] * 50001
        exact = [10 * 10 ** (k / 10000) for k in points]
        ltspice = [10.0]
        for _ in points[1:]:
            ltspice.append(ltspice[-1] * 10 ** 1e-4)
        self.assertGreater(max(abs(a / b - 1) for a, b in zip(ltspice, exact)), 1e-12)
        self.assertIsNone(score(ltspice, {'V(out)': wave}, exact, {'v(out)': wave})[2])
        with self.assertRaisesRegex(Exception, 'frequency grid differs'):
            score(ltspice, {'V(out)': wave}, [f * (1 + 1e-10) for f in exact], {'v(out)': wave})


class TraceMappingTest(TestCase):
    NET = '\n'.join(['* title', 'R1 N001 0 1k', 'V§Supply in N001 AC 1', 'X§X2 N001 in out opamp',
                     '.subckt opamp - + OUT', 'R1 OUT N009 10', '.ends opamp', '.end'])

    def member(self, instance, order, path=(), kind='PRIMITIVE'):
        return dict(instance=instance, spiceOrder=order, occurrencePath=list(path), kind=kind)

    def test_groups_take_ltspice_node_names_through_root_device_pins(self):
        result = dict(groups=[
            dict(ground=False, physicalMembers=[self.member('R1', 1), self.member('R1', 1, ['X2']),
                                                self.member('X2', 1, kind='PARENT_PIN')], voltageV=[[1, 2]]),
            dict(ground=False, physicalMembers=[self.member('X2', 3, kind='PARENT_PIN')], voltageV=[[3, 4]]),
            dict(ground=False, physicalMembers=[self.member('R1', 2, ['X2'])], voltageV=[[5, 6]]),
            dict(ground=True, physicalMembers=[self.member('R1', 2)], voltageV=[[0, 0]])],
            currents=[dict(instance='Supply', currentA=[[7, 8]]), dict(instance='X2:R1', currentA=[[9, 0]]),
                      dict(instance='T1 port 2', currentA=[[2, 3]]),
                      dict(instance='Q1 collector', currentA=[[4, 5]])],
            hierarchy=dict(ports=[dict(external=dict(instance='X2', occurrencePath=[]), internal=dict(instance='OUT'),
                                       currentIntoChildA=[[1, 1]])]))
        with TemporaryDirectory() as name:
            (Path(name) / 'gecko-ac.json').write_text(json.dumps(result))
            traces = gecko_traces(accept.read_gecko(Path(name) / 'gecko-ac.json'), self.NET)
        self.assertEqual(traces, {'v(n001)': [1 + 2j], 'v(out)': [3 + 4j], 'i(supply)': [7 + 8j],
                                  'i(x2:r1)': [9 + 0j], 'ix(x2:out)': [1 + 1j],
                                  'ib(t1)': [2 + 3j], 'id(t1)': [-2 - 3j],
                                  'ic(q1)': [4 + 5j], 'is(q1)': [0j]})
        self.assertEqual(trace_key('I(V§Supply)'), 'i(supply)')

    def test_a_group_spanning_two_ltspice_nodes_is_a_failure(self):
        result = dict(groups=[dict(ground=False, voltageV=[], physicalMembers=[
            self.member('R1', 1), self.member('R1', 2)])], currents=[])
        with self.assertRaisesRegex(Exception, 'several LTspice nodes'):
            gecko_traces(result, self.NET)


class SummaryTest(TestCase):
    def test_failures_group_by_stage_and_normalised_cause_largest_first(self):
        rows = [dict(id='001', verdict='failed', stage='import',
                     message='import failed: CONVERSION_FAILED: /mnt/d/x/author/Tof/Sub circuits/a b.asc [X2]:57 Unknown scalar parameter: rol'),
                dict(id='002', verdict='failed', stage='import',
                     message='import failed: CONVERSION_FAILED: D:\\y\\c.asc [X1]:12 Unknown scalar parameter: rol'),
                dict(id='003', verdict='failed', stage='compare', message='Gecko lacks 2 LTspice traces: V(n001), I(R2)'),
                dict(id='004', verdict='accepted', stage=None, message=None)]
        summary = summarize(rows)
        self.assertEqual(summary['accepted'], ['004'])
        self.assertEqual(summary['failed_by_stage'], {'import': 2, 'compare': 1})
        first, second = summary['failure_groups']
        self.assertEqual((first['stage'], first['count'], first['ids']), ('import', 2, ['001', '002']))
        self.assertEqual(first['cause'], 'import failed: CONVERSION_FAILED: <file> []:# Unknown scalar parameter: rol')
        self.assertEqual(second['cause'], cause('Gecko lacks 5 LTspice traces: I(C1)'))

    def test_select_filters_by_declared_analysis_and_id(self):
        inventory = [dict(id='001', original_analyses=['.tran 1m']),
                     dict(id='002', original_analyses=['.AC dec 10 1 1k']),
                     dict(id='003', original_analyses=['.ac lin 5 1 2'])]
        self.assertEqual([c['id'] for c in select(inventory, 'ac', 'all')], ['002', '003'])
        self.assertEqual([c['directive'] for c in select(inventory, 'ac', '3')], ['.ac lin 5 1 2'])
        self.assertEqual([c['id'] for c in select(inventory, 'tran', 'all')], ['001'])


class BatchTest(TestCase):
    def test_parallel_rows_stay_in_case_order_and_a_full_drive_stops_the_next_cases(self):
        both = threading.Barrier(2, timeout=10)  # Breaks when the first two cases do not run at the same time.

        def run(ctx, case):
            both.wait()
            time.sleep(0.05 if case['id'] == '001' else 0)
            return dict(id=case['id'], verdict='accepted', stage=None, message=None)

        cases = [dict(id=f'{n:03}') for n in range(1, 5)]
        with TemporaryDirectory() as folder, \
                patch.object(accept, 'require_free_space', side_effect=[1, 1, RuntimeError('full'), RuntimeError('full')]):
            rows, stopped = accept.run_batch(dict(out=Path(folder)), cases, 2, run)
            written = (Path(folder) / 'results.jsonl').read_text().splitlines()
        self.assertEqual([row['id'] for row in rows], ['001', '002'])
        self.assertEqual((len(written), stopped), (2, 'full'))

    def test_the_import_command_ends_with_the_law_flags(self):
        ctx = dict(tmp=Path('t'), harness=Path('h'), jar=Path('j'), stock=Path('s'), author=Path('a'), timeout=1)
        for analysis in ('ac', 'tran'):
            with patch('accept.execute') as execute:
                execute.return_value.configure_mock(returncode=0, stdout='{"ipes_parse":"passed"}', stderr='')
                accept.import_case(dict(ctx, analysis=analysis), Path('x.asc'), Path('x.ipes'))
            options = execute.call_args.args[1]
            options = options[options.index('--symbols'):]
            laws = [index for index, option in enumerate(options) if option.endswith(('-sources', '-diodes', '-transistors'))]
            self.assertEqual(laws, list(range(len(options) - len(laws), len(options))), analysis)
            self.assertEqual((len(options) - len(laws)) % 2, 0, analysis)

    def test_large_case_files_are_compressed(self):
        with TemporaryDirectory() as name:
            folder = Path(name)
            (folder / 'large.csv').write_bytes(b'1' * (accept.KEEP_PLAIN + 1))
            (folder / 'row.json').write_bytes(b'{}')
            accept.compress(folder)
            self.assertEqual(sorted(p.name for p in folder.iterdir()), ['large.csv.gz', 'row.json'])
            self.assertEqual(len(gzip.open(folder / 'large.csv.gz').read()), accept.KEEP_PLAIN + 1)


class TransientDeclarationTest(TestCase):
    """The window and the switching period come from the schematic, before the comparison (#228)."""

    def stage(self, call, *args):
        with self.assertRaises(StageError) as raised:
            call(*args)
        return raised.exception.stage

    def test_window_is_the_recording_interval_of_the_directive(self):
        self.assertEqual(transient_window('.tran 0 5.8m 4.8m 50n'), (4.8e-3, 5.8e-3))
        self.assertEqual(transient_window('.TRAN 0 8m 5.5m uic'), (5.5e-3, 8e-3))
        self.assertEqual(transient_window('.tran 0 10m'), (0.0, 10e-3))
        self.assertEqual(transient_window('.tran 10m startup'), (0.0, 10e-3))
        self.assertEqual(self.stage(transient_window, '.tran 0 {Tstop}'), 'declare')

    def test_period_parameter_wins_over_a_pulse_source(self):
        net = '.param fsw=100k L=10u\nV1 g 0 PULSE(0 10 0 1n 1n 5u 20u)\n'
        self.assertEqual(switching_period(net), (1e-5, '.param fsw'))
        self.assertEqual(switching_period('.param Ts = 4u fsw=1/Ts\n'), (4e-6, '.param ts'))

    def test_smallest_root_pulse_period_is_the_fallback(self):
        net = '\n'.join(['V§Load a 0 PULSE(0 1 5m 1u 1u 1m 2m)', 'V1 g 0 PULSE(0 10 0 1n 1n 5u 10u)',
                         'V2 s 0 PULSE(0 1 1m 1u 1u)', '.subckt pwm a b', 'V9 a b PULSE(0 1 0 1n 1n 1u 2u)', '.ends'])
        self.assertEqual(switching_period(net), (1e-5, 'PULSE of v1'))

    def test_a_schematic_without_a_declared_period_fails_at_the_declare_stage(self):
        net = '.param fsw={fclk/2}\nV1 a 0 PULSE(0 1 0 1n 1n {D*Ts} {Ts})\nR1 a 0 1\n'
        self.assertEqual(self.stage(switching_period, net), 'declare')

    def test_an_averaged_model_uses_a_hundredth_of_the_recording(self):
        self.assertAlmostEqual(case_period('025', '', (4.8e-3, 5.8e-3), None, None)[0], 1e-5)
        self.assertEqual(self.stage(case_period, '001', 'R1 a 0 1\n', (0, 1), None, None), 'declare')

    def test_a_variable_frequency_circuit_uses_the_median_recorded_cycle(self):
        times = [i * 1e-7 for i in range(10001)]  # 1 ms
        square = lambda period: [5.0 * (i % period >= period / 2) for i in range(10001)]
        traces = {'V(sw)': square(40), 'V(gate)': square(40), 'V(slow)': square(3000), 'V(rare)': square(400),
                  'V(dc)': [5.0] * 10001, 'V(x1:n1)': square(10), 'I(L1)': square(10)}
        period, origin = case_period('027', '', (0.0, 1e-3), times, traces)
        self.assertAlmostEqual(period, 4e-6)
        self.assertIn('LTspice', origin)
        flat = {'V(dc)': traces['V(dc)'], 'V(slow)': traces['V(slow)']}
        self.assertEqual(self.stage(case_period, '027', '', (0.0, 1e-3), times, flat), 'declare')

    def test_a_finer_reference_changes_only_the_step_of_the_directive(self):
        net = 'V1 a 0 1\n.tran 0 7.5m 5.5m uic\n.end\n'
        text, directive = fine_netlist(net, 1e-5)
        self.assertEqual(text, f'V1 a 0 1\n{directive}\n.end\n')
        self.assertEqual(transient_window(directive), transient_window('.tran 0 7.5m 5.5m uic'))
        self.assertTrue(directive.endswith(' uic'))
        self.assertAlmostEqual(edge_tolerance(directive, 1e-5), 1e-7, places=15)
        self.assertEqual(self.stage(lambda text: fine_netlist(text, 1e-5), net + net), 'ltspice')

    def test_a_mains_period_does_not_set_a_long_step(self):
        self.assertAlmostEqual(gecko_step(1e-5), 2e-8, places=15)
        self.assertEqual(gecko_step(.02), 2.5e-6)

    def test_an_edge_can_move_two_reference_steps_and_at_most_one_percent_of_the_period(self):
        for directive, expected in (('.tran 0 50u 30u 20n', 4e-8), ('.tran 0 5m 0 1u uic', 1e-7), ('.tran 0 5m 1m uic', 1e-7)):
            self.assertAlmostEqual(edge_tolerance(directive, 1e-5), expected, places=15)


class TransientScoreTest(TestCase):
    TIMES = [i / 1e6 for i in range(101)]  # 100 us recording, Ts = 10 us
    WAVE = [1 + 0.5 * (i % 10 < 5) for i in range(101)]
    REF = {'V(out)': WAVE, 'V(quiet)': [0.0] * 101, 'I(R1)': WAVE, 'V(x1:n001)': WAVE}

    def run_score(self, candidate, times=None):
        return score_transient(self.TIMES, self.REF, times or self.TIMES, candidate, (0.0, 1e-4), 1e-5, 1e-7)

    def test_identical_voltages_pass_and_currents_are_listed_not_compared(self):
        row, files, failure = self.run_score({'v(out)': self.WAVE, 'v(quiet)': [0.0] * 101})
        self.assertIsNone(failure)
        self.assertEqual((row['trace_count'], row['point_count']), (2, 101))
        self.assertEqual(row['currents_not_recorded'], ['I(R1)'])
        self.assertEqual(row['ltspice_only_internal'], ['V(x1:n001)'])
        self.assertEqual(set(files), {'compare.json'})

    def test_an_oscillator_trace_can_pass_on_its_cycles(self):
        square = lambda period: [5.0 * (i % period < period / 2) for i in range(20001)]
        times = [i / 1e8 for i in range(20001)]  # 200 us, period about 10 us
        run = lambda candidate, oscillator: score_transient(times, {'V(out)': square(1000)}, times, {'v(out)': candidate},
                                                            (0.0, 2e-4), 1e-5, 1e-7, oscillator)
        self.assertIsNotNone(run(square(1006), False)[2])
        row, _, failure = run(square(1006), True)
        self.assertEqual((failure, row['cycle_traces']), (None, ['V(out)']))
        self.assertLessEqual(row['worst_ratio'], 1)
        self.assertIsNotNone(run(square(1030), True)[2])
        self.assertIsNotNone(run([0.0] * 20001, True)[2])

    def test_absolute_tolerance_is_one_millionth_of_the_largest_reference_voltage(self):
        noise = lambda level: {'v(out)': self.WAVE, 'v(quiet)': [level] * 101}
        row, _, failure = self.run_score(noise(1e-6))
        self.assertIsNone(failure)
        self.assertAlmostEqual(row['absolute_tolerance'], 1.5e-6)
        self.assertEqual(self.run_score(noise(2e-6))[0]['failing_traces'], ['V(quiet)'])

    def test_five_percent_error_fails(self):
        row, _, failure = self.run_score({'v(out)': [1.05 * v for v in self.WAVE], 'v(quiet)': [0.0] * 101})
        self.assertIn('1 of 2 traces fail transient-windowed-v3', failure)
        self.assertEqual((row['failing_traces'], row['worst_trace']), (['V(out)'], 'V(out)'))
        self.assertGreater(row['worst_ratio'], 1)

    def test_voltage_missing_in_gecko_fails(self):
        self.assertEqual(self.run_score({'v(out)': self.WAVE})[2], 'Gecko lacks 1 LTspice traces: V(quiet)')

    def test_a_bound_sample_that_differs_by_rounding_is_on_the_bound(self):
        rounded = [i * 1e-6 for i in range(101)]
        self.assertLess(rounded[-1], 1e-4)
        self.assertIsNone(self.run_score({'v(out)': self.WAVE, 'v(quiet)': [0.0] * 101}, rounded)[2])

    def test_candidate_that_stops_before_the_declared_stop_fails(self):
        candidate = {'v(out)': self.WAVE[:-1], 'v(quiet)': [0.0] * 100}
        with self.assertRaisesRegex(StageError, 'full declared coverage in the candidate'):
            self.run_score(candidate, self.TIMES[:-1])


class TransientFileTest(TestCase):
    def test_a_raw_file_and_a_gecko_file_give_their_traces(self):
        with TemporaryDirectory() as folder:
            raw, signals = Path(folder, 'a.raw'), Path(folder, 'a.bin')
            head = ('Title: x\nPlotname: Transient Analysis\nFlags: real forward\nNo. Variables: 3\nNo. Points: 2\n'
                    'Offset: 1.0\nVariables:\n\t0\ttime\ttime\n\t1\tV(out)\tvoltage\n\t2\tI(R1)\tdevice_current\nBinary:\n')
            raw.write_bytes(head.encode('utf-16-le') + struct.pack('<dffdff', 0, 5, 1, -.5, 6, 2))
            times, traces = read_transient_raw(raw)
            self.assertEqual(times.tolist(), [1, 1.5])
            self.assertEqual({name: values.tolist() for name, values in traces.items()}, {'V(out)': [5, 6], 'I(R1)': [1, 2]})
            signals.write_bytes(b'2,V_N1,V_gate,other\n' + struct.pack('>dd6f', 1, 1.5, 5, 6, 7, 8, 9, 9))
            times, traces = read_gecko_signals(signals, {'N1': 'out'})
            self.assertEqual(times.tolist(), [1, 1.5])
            self.assertEqual({name: values.tolist() for name, values in traces.items()}, {'v(out)': [5, 6], 'v(gate)': [7, 8]})


class TransientNodeMappingTest(TestCase):
    NET = 'V1 in 0 PULSE(0 1 0 1n 1n 5u 10u)\nR§Load in N001 1k\nC1 N001 0 10n\nS1 out N001 g 0 SW\n'

    def test_gecko_labels_take_ltspice_node_names_through_shared_root_devices(self):
        terminals = {'V1': ['N1', '0'], 'Load': ['N1', 'N2'], 'C1': ['N2', '0'], 'VOLT.N2': []}
        self.assertEqual(label_nodes(terminals, self.NET), {'N1': 'in', 'N2': 'n001', '0': '0'})

    def test_a_gate_output_takes_the_node_of_its_output_pin(self):
        net = 'A1 in 0 0 0 0 qb q 0 BUF\n'
        self.assertEqual(label_nodes({'BA1_Q': ['N1', '0'], 'BA1_NQ': ['N2', '0']}, net), {'N1': 'q', 'N2': 'qb', '0': '0'})

    def test_a_label_on_two_ltspice_nodes_is_a_failure(self):
        with self.assertRaisesRegex(StageError, 'several LTspice nodes'):
            label_nodes({'V1': ['N1', '0'], 'C1': ['N1', '0']}, self.NET)


if __name__ == '__main__':
    main()

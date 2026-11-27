"""Spike #162: score Gecko CSVs against LTspice CSVs with transient_compare.py (#191 policy v2) plus plain numbers.

Usage: python3 compare.py OUT_DIR   (expects OUT_DIR/ref/<id>.csv and OUT_DIR/gecko/<id>-gecko-dt*.csv)
Writes OUT_DIR/results.json and prints one table row per (case, dt, signal).
"""
import csv
import io
import json
import math
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from transient_compare import compare, compare_case_inputs  # noqa: E402

# Declared before comparison: recording interval, switching/excitation period, signals, absolute tolerances.
CASES = {
    '451': dict(start=0.0, stop=200e-6, ts=200e-6, signals=['V(in)', 'V(out)']),
    '438': dict(start=0.0, stop=100e-6, ts=10e-6, signals=['V(in)', 'V(n003)', 'V(out1)', 'I(Lf)']),
    # Derived variants of 438 (load R1 = 10 and 1 ohm instead of 1k) to raise the gain of the loop through B1.
    **{f'438r{load}': dict(start=0.0, stop=100e-6, ts=10e-6, signals=['V(in)', 'V(n003)', 'V(out1)', 'I(Lf)'])
       for load in (100, 30, 10, 1)},
}
ATOL = {'V': 1e-3, 'A': 1e-6}


def load(path):
    rows = list(csv.reader(open(path)))
    header, data = rows[0], [[float(x) for x in row] for row in rows[1:]]
    return {name: [row[i] for row in data] for i, name in enumerate(header)}


def table(trace, names):
    stream = io.StringIO()
    writer = csv.writer(stream, lineterminator='\n')
    writer.writerow(['time'] + [f'{n} [{n[0]}]'.replace('[I]', '[A]') for n in names])
    for i, t in enumerate(trace['time']):
        writer.writerow([repr(t)] + [repr(trace[n][i]) for n in names])
    return stream.getvalue().encode()


def main(out):
    out = Path(out)
    results = []
    print(f'{"case":5} {"dt":>7} {"signal":8} {"pass":5} {"max|err|":>10} {"/pkpk":>8} {"peak/lim":>9} '
          f'{"rmse/lim(full)":>14} {"worst win/lim":>13}')
    for case, spec in CASES.items():
        ref = load(out / 'ref' / f'{case}.csv')
        for path in sorted(out.glob(f'gecko/{case}-gecko-dt*.csv'), key=lambda p: -float(p.stem.split('dt')[1][:-1].replace('p', '.'))):
            gecko = load(path)
            finite = [all(map(math.isfinite, row)) for row in zip(*gecko.values())]
            if not all(finite):
                t = gecko['time'][finite.index(False)]
                print(f'{case:5} {path.stem.split("dt")[1]:>7} diverged: first nonfinite sample at {t:.4g} s')
                results.append(dict(case=case, dt=path.stem.split('dt')[1], diverged_at=t))
                continue
            # LTspice stops one ulp before the declared stop: hold its last value. Gecko runs one step past it.
            stop = spec['stop']
            for trace in (ref,):
                if trace['time'][-1] < stop:
                    for name in trace:
                        trace[name].append(stop if name == 'time' else trace[name][-1])
            names = spec['signals']
            manifest = dict(start=spec['start'], stop=stop, ts=spec['ts'],
                            signals=[dict(name=n, unit='A' if n[0] == 'I' else 'V', atol=ATOL['A' if n[0] == 'I' else 'V'])
                                     for n in names])
            files = {'manifest': json.dumps(manifest).encode(), 'reference': table(ref, names), 'candidate': table(gecko, names)}
            report = compare_case_inputs(lambda key: files[key], {}, policy='transient-windowed-v2')
            dt = path.stem.split('dt')[1]
            for name in names:
                m = report['signals'][name]
                pkpk = max(ref[name]) - min(ref[name])
                worst = max((w for row in m['sliding'] for w in row['worst'].values()),
                            key=lambda w: w['error'] / w['limit'])
                row = dict(case=case, dt=dt, signal=name, passed=m['passed'], max_abs_error=m['peak']['error'],
                           error_over_pkpk=m['peak']['error'] / pkpk, peak_ratio=m['peak']['error'] / m['peak']['limit'],
                           full_rmse_ratio=m['full']['waveform_rmse']['error'] / m['full']['waveform_rmse']['limit'],
                           full_rmse=m['full']['waveform_rmse']['error'],
                           worst_window_ratio=worst['error'] / worst['limit'], peak_time=m['peak']['start'])
                results.append(row)
                print(f'{case:5} {dt:>7} {name:8} {str(m["passed"]):5} {row["max_abs_error"]:10.4g} '
                      f'{row["error_over_pkpk"]:8.3%} {row["peak_ratio"]:9.3f} {row["full_rmse_ratio"]:14.3f} '
                      f'{row["worst_window_ratio"]:13.3f}')
    # Zero-delay counterfactual for 438: B2 evaluated in the same step, out1 = ratio * V(n003) * 1k/(1k + 1u).
    ref, ratio = load(out / 'ref' / '438.csv'), 1 / 0.995 * math.sqrt(37.5 / 606)
    ref['time'].append(100e-6)
    ref['V(out1)'].append(ref['V(out1)'][-1])
    for dt in ('100n', '50n', '25n', '12p5n'):
        gecko = load(out / 'gecko' / f'438-gecko-dt{dt}.csv')
        candidate = [ratio * v * 1e3 / (1e3 + 1e-6) for v in gecko['V(n003)']]
        m = compare(zip(ref['time'], ref['V(out1)']), zip(gecko['time'], candidate), start=0, stop=100e-6, ts=10e-6,
                    atol=ATOL['V'], policy='transient-windowed-v2')
        row = dict(case='438-zero-delay', dt=dt, signal='V(out1)', passed=m['passed'], max_abs_error=m['peak']['error'],
                   full_rmse_ratio=m['full']['waveform_rmse']['error'] / m['full']['waveform_rmse']['limit'])
        results.append(row)
        print(f'438 zero-delay counterfactual {dt:>6} V(out1) pass={m["passed"]} max|err|={row["max_abs_error"]:.3g} '
              f'rmse/lim(full)={row["full_rmse_ratio"]:.3f}')
    (out / 'results.json').write_text(json.dumps(results, indent=2))


if __name__ == '__main__':
    main(sys.argv[1])

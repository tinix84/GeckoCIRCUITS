"""Compare one signed transient signal on a predeclared physical time interval."""

import argparse
import csv
from hashlib import sha256
import io
import json
import math

import numpy as np

QUIET_WINDOW_FLOOR = .5  # User decision on #228, policy v3: the least window scale, as a fraction of the signal scale.


def _trace(rows):
    """Times and values of an iterable of pairs, or of a (times, values) tuple of arrays."""
    arrays = isinstance(rows, tuple) and all(isinstance(row, np.ndarray) for row in rows)
    table = [np.asarray(row, float) for row in rows] if arrays else np.array(list(rows), float).reshape(-1, 2).T
    times, values = table
    if not np.isfinite(times).all() or not np.isfinite(values).all():
        raise ValueError('Use finite times and values')
    if (np.diff(times) <= 0).any():
        raise ValueError('Use strictly increasing times')
    if len(times) < 2:
        raise ValueError('Supply at least two samples per trace')
    return times, values


def _finite(number):
    if not math.isfinite(number):
        raise ValueError('Signal or time exceeds the numeric range')
    return number


def _finite_all(array):
    if not np.isfinite(array).all():
        raise ValueError('Signal or time exceeds the numeric range')
    return array


def _interpolate(left, right, fraction):
    # A weighted sum avoids overflow in right - left for opposite signs.
    return np.where(left == right, left, (1 - fraction) * left + fraction * right)


def _sample(trace, points):
    """Linear trace value at each point. A point outside the trace takes the value of the nearest end."""
    times, values = trace
    points = np.clip(points, times[0], times[-1])
    index = np.minimum(np.searchsorted(times, points, side='right') - 1, len(times) - 2)
    fraction = (points - times[index]) / _finite_all(times[index + 1] - times[index])
    return _interpolate(values[index], values[index + 1], fraction)


def _square_integral(left, right, width):
    # Midpoint and slope contributions integrate a linear waveform squared.
    middle = left * 0.5 + right * 0.5
    half_change = right * 0.5 - left * 0.5
    result = _finite_all((middle * middle + half_change * half_change / 3) * width)
    if ((result == 0) & ((left != 0) | (right != 0)) & (width != 0)).any():
        raise ValueError('Signal or time falls below the numeric range')
    return result


class _Integrals:
    """Integrals of (error, reference^2, candidate^2, error^2) between two times, for arrays of windows.

    Range sums of a binary tree keep a large startup from erasing quiet tail energy.
    In the grid intervals that `ignored` marks, the candidate counts as equal to the reference."""

    def __init__(self, grid, values, ignored):
        self.grid, self.values, self.ignored = grid, values, ignored
        self.size = len(grid) - 1
        self.levels = [self._moments(np.arange(self.size), grid[:-1], grid[1:])]
        while self.levels[-1].shape[1] > 1:
            level = self.levels[-1]
            if level.shape[1] % 2:
                level = np.pad(level, ((0, 0), (0, 1)))
            self.levels.append(_finite_all(level[:, ::2] + level[:, 1::2]))

    def _moments(self, index, begin, end):
        t0, t1 = self.grid[index], self.grid[index + 1]
        left, right = ([_interpolate(row[index], row[index + 1], (time - t0) / (t1 - t0)) for row in self.values]
                       for time in (begin, end))
        width, ignored = end - begin, self.ignored[index]
        reference, candidate, error = (_square_integral(a, b, width) for a, b in zip(left, right))
        return np.stack([np.where(ignored, 0.0, _finite_all((left[2] * 0.5 + right[2] * 0.5) * width)),
                         reference, np.where(ignored, reference, candidate), np.where(ignored, 0.0, error)])

    def between(self, begin, end):
        # Blocks of windows fit in the processor cache. That is several times faster than all windows in one step.
        blocks = [self._block(begin[i:i + 16384], end[i:i + 16384]) for i in range(0, len(begin), 16384)]
        return _finite_all(np.concatenate(blocks, axis=1))

    def _block(self, begin, end):
        first = np.minimum(np.searchsorted(self.grid, begin, side='right') - 1, self.size - 1)
        last = np.minimum(np.searchsorted(self.grid, end, side='right') - 1, self.size - 1)
        total = self._moments(first, begin, np.minimum(end, self.grid[first + 1]))
        total += np.where(last > first, self._moments(last, np.maximum(begin, self.grid[last]), end), 0.0)
        left, right = first + 1, last
        for level in self.levels:
            if not (left < right).any():
                break
            take = np.flatnonzero((left < right) & (left % 2 == 1))
            total[:, take] += level[:, left[take]]
            left[take] += 1
            take = np.flatnonzero((left < right) & (right % 2 == 1))
            right[take] -= 1
            total[:, take] += level[:, right[take]]
            left, right = left // 2, right // 2
        return total


def _metric(error, scale, fraction, atol, begin, end):
    limit = max(atol, fraction * scale)
    return dict(error=error, limit=limit, reference_scale=scale, relative_fraction=fraction,
                start=begin, stop=end, passed=error <= limit)


def _window_metrics(integrals, begin, end, atol, floor, full=False):
    """The worst window of each check, for arrays of window bounds. The floor is the least scale of a window."""
    duration = end - begin
    mean_error, reference_energy, candidate_energy, error_energy = integrals.between(begin, end)
    # Divide square roots to avoid overflowing the intermediate mean square.
    root_duration = np.sqrt(duration)
    reference_rms = _finite_all(np.sqrt(reference_energy) / root_duration)
    candidate_rms = _finite_all(np.sqrt(candidate_energy) / root_duration)
    scale = np.maximum(reference_rms, floor)
    checks = {'average': (abs(mean_error / duration), .01),
              'waveform_rmse': (_finite_all(np.sqrt(error_energy) / root_duration), .02 if full else .03)}
    if not full:
        checks['rms_value'] = (abs(candidate_rms - reference_rms), .03)
    metrics = {}
    for name, (error, fraction) in checks.items():
        limit = np.maximum(atol, fraction * scale)
        ratio = np.where(error == 0, 0.0, np.where(limit == 0, np.inf, error / np.where(limit == 0, 1, limit)))
        ties = np.flatnonzero(ratio == ratio.max())
        worst = ties[np.argmax(error[ties])]
        metrics[name] = _metric(float(error[worst]), float(scale[worst]), fraction, atol,
                                float(begin[worst]), float(end[worst]))
    return metrics


def _reference_edges(trace, tolerance, threshold):
    """Level changes of the reference: (first, last, level before, level after).

    An edge changes the level by more than the threshold in one tolerance. A change that takes longer than one
    tolerance is a waveform and not an edge. Changes less than half a tolerance apart are one edge with an overshoot.
    If the level then returns, they are a spike and not an edge, so all checks apply to it."""
    times, half = trace[0], tolerance / 2
    points = np.unique(np.concatenate((times - half, times + half)))
    change = _sample(trace, points + half) - _sample(trace, points - half)
    sign = np.where(abs(change) > threshold, np.sign(change), 0)
    spans = []
    for run in np.split(np.arange(len(points)), np.flatnonzero(np.diff(sign)) + 1):
        first, last = float(points[run[0]]) - half, float(points[run[-1]]) + half
        if not sign[run[0]]:
            continue
        # A change has one tolerance on each side of it. A span that is shorter holds two changes near each other.
        if spans and first < spans[-1][1] + half and min(last - first, spans[-1][1] - spans[-1][0]) < 1.5 * tolerance:
            spans[-1][1:] = [last, spans[-1][2] + 1]
        else:
            spans.append([first, last, 1])
    edges = []
    for first, last, changes in spans:
        before, after = (float(value) for value in _sample(trace, np.array([first, last])))
        if last - first <= (3 if changes == 1 else 4) * tolerance and abs(after - before) > threshold:
            edges.append((first, last, before, after))
    return edges


def _crossings(trace, first, last, level, rising):
    times = trace[0]
    points = np.concatenate(([first], times[(times > first) & (times < last)], [last]))
    above = (_sample(trace, points) >= level) == rising
    index = np.flatnonzero(~above[:-1] & above[1:])
    left, right = _sample(trace, points[index]), _sample(trace, points[index + 1])
    return points[index] + (level - left) / (right - left) * (points[index + 1] - points[index])


def _edge_timing(reference, candidate, edges, tolerance, start, stop):
    """Distance from each reference edge to the nearest candidate edge. An edge at a bound of the recording is not timed."""
    timed = [edge for edge in edges if edge[0] >= start and edge[1] <= stop]
    worst, missing = None, []
    for first, last, before, after in timed:
        level, rising = before / 2 + after / 2, after > before
        at, found = (_crossings(trace, first, last, level, rising) for trace in (reference, candidate))
        offset = float(abs(at[:, None] - found).min()) if len(at) and len(found) else None
        if offset is None:
            missing.append(first / 2 + last / 2)
        elif worst is None or offset > worst['error']:
            worst = dict(error=offset, limit=tolerance, start=first, stop=last)
    return dict(tolerance=tolerance, found=len(edges), timed=len(timed), missing=missing, worst=worst,
                passed=not missing and (worst is None or worst['error'] <= tolerance))


def compare(reference, candidate, *, start, stop, ts, atol, scale=None, policy='transient-windowed-v1',
            edge_tolerance=None):
    """Return metric evidence for iterables of (time in seconds, signed value).

    Policy v3 is v2 with an edge tolerance in seconds. Near each edge of the reference, the error does not
    count in any check, and the candidate must have the same edge within the tolerance. The scale of a window
    is its reference RMS, but at least half of the signal scale: a signal that rings around zero has windows
    with almost no RMS."""
    if not all(math.isfinite(x) for x in (start, stop, ts, atol)) or not start < stop or ts <= 0 or atol < 0:
        raise ValueError('Specify finite start < stop, Ts > 0, and atol >= 0')
    long_window = _finite(10 * ts)
    span = _finite(stop - start)
    if policy not in ('transient-windowed-v1', 'transient-windowed-v2', 'transient-windowed-v3'):
        raise ValueError('Use a supported transient policy')
    recorded = policy != 'transient-windowed-v1'
    if (policy == 'transient-windowed-v3') != (edge_tolerance is not None):
        raise ValueError('Specify an edge tolerance for transient-windowed-v3 only')
    if edge_tolerance is not None and not 0 < edge_tolerance <= ts / 10:
        raise ValueError('Use an edge tolerance above zero and at most Ts / 10')
    if policy == 'transient-windowed-v1' and span < long_window:
        raise ValueError('Supply coverage for both Ts and 10 Ts windows')
    if recorded:
        if start < 0:
            raise ValueError('Use a nonnegative recording start time')
        if span < ts:
            raise ValueError('Supply at least one complete Ts window')
    if scale is not None and (not math.isfinite(scale) or scale < 0):
        raise ValueError('Specify a finite, nonnegative signal scale')
    reference, candidate = _trace(reference), _trace(candidate)
    for name, (times, _) in (('reference', reference), ('candidate', candidate)):
        if times[0] > start or times[-1] < stop:
            raise ValueError(f'Supply full declared coverage in the {name} trace')
    recorded_values = reference[1][(reference[0] > start) & (reference[0] < stop)]
    reference_peak = float(abs(np.concatenate((_sample(reference, np.array([start, stop])), recorded_values))).max())
    signal_scale = reference_peak if scale is None else scale
    edges = _reference_edges(reference, edge_tolerance, max(atol, .10 * signal_scale)) if edge_tolerance else []
    inside = np.concatenate((reference[0], candidate[0],
                             np.array([bound for edge in edges for bound in edge[:2]])))
    grid = np.concatenate(([start], np.unique(inside[(inside > start) & (inside < stop)]), [stop]))
    ref, cand = _sample(reference, grid), _sample(candidate, grid)
    values = np.stack([ref, cand, _finite_all(cand - ref)])
    ignored, counted = np.zeros(len(grid) - 1, bool), np.ones(len(grid), bool)
    for first, last, _, _ in edges:
        low, high = np.searchsorted(grid, [first, last])
        ignored[low:high] = True
        counted[low + (first >= start):high] = False
    peak_index = int(np.argmax(np.where(counted, abs(values[2]), -1)))
    peak = _metric(float(abs(values[2][peak_index]) * counted[peak_index]), signal_scale, .10, atol,
                   float(grid[peak_index]), float(grid[peak_index]))
    integrals = _Integrals(grid, values, ignored)
    floor = QUIET_WINDOW_FLOOR * signal_scale if edge_tolerance else 0.0
    full = _window_metrics(integrals, np.array([start]), np.array([stop]), atol, floor, full=True)
    sliding = []
    for requested in (ts, long_window):
        width = min(requested, span) if recorded else requested
        tail = start if recorded and width == span else stop - width
        if tail < start:
            raise ValueError('Window bounds exceed numeric precision')
        starts = np.concatenate(([start, tail], grid, grid - width))
        starts = np.unique(starts[(starts >= start) & (starts <= tail)])
        ends = np.where(starts == tail, stop, np.minimum(stop, starts + width))
        if (ends <= starts).any():
            raise ValueError('Window duration falls below time precision')
        row = dict(duration=width, evaluated=len(starts), worst=_window_metrics(integrals, starts, ends, atol, floor))
        if recorded:
            row.update(requested_duration=requested, shortened=width < requested)
        sliding.append(row)
    timing = _edge_timing(reference, candidate, edges, edge_tolerance, start, stop) if edge_tolerance else None
    passed = all(m['passed'] for m in [peak, *full.values(),
                                     *(m for row in sliding for m in row['worst'].values()), *([timing] if timing else [])])
    return dict(scope='transient_metrics_only', passed=passed, start=start, stop=stop, ts=ts,
                absolute_tolerance=atol, signal_scale=signal_scale,
                scale_origin='reference_peak' if scale is None else 'predeclared',
                input_extents={'reference': reference[0][[0, -1]].tolist(),
                               'candidate': candidate[0][[0, -1]].tolist()},
                union_knot_count=len(grid), peak=peak, full=full, sliding=sliding,
                window_protocol='union_knots_and_shifted_knots_plus_head_and_tail', **(dict(edges=timing) if timing else {}))


def _held_level(values, widths, spike):
    """The lowest and the highest level that the trace holds for longer than the spike time in seconds."""
    order = np.argsort(values, kind='stable')
    share = np.cumsum(widths[order])
    last = len(values) - 1
    first, final = (min(int(np.searchsorted(share, time)), last) for time in (spike, share[-1] - spike))
    return values[order[first]], values[order[final]]


def _cycles(trace, start, stop, low, high, spike):
    """Start time, period, low level and high level of each complete cycle, one column per cycle.

    A cycle starts when the trace rises to `high` after it was at or below `low`, so a ripple does not start a cycle.
    A level that lasts less than the spike time does not count."""
    times = np.concatenate(([start], trace[0][(trace[0] > start) & (trace[0] < stop)], [stop]))
    values = _sample(trace, times)
    marks = np.flatnonzero((values <= low) | (values >= high))
    up = values[marks] >= high
    rises = marks[1:][up[1:] & ~up[:-1]]
    left, right = values[rises - 1], values[rises]
    at = times[rises - 1] + (high - left) / (right - left) * (times[rises] - times[rises - 1])
    widths = np.gradient(times)
    levels = [_held_level(values[i:j], widths[i:j], spike) for i, j in zip(rises[:-1], rises[1:])]
    return np.vstack([at[:-1], np.diff(at), np.array(levels).reshape(-1, 2).T])


def compare_cycles(reference, candidate, *, start, stop, ts, atol):
    """Compare the period and the amplitude of a free-running oscillator, cycle by cycle.

    A small period error adds up in a free-running oscillator, so its time points cannot agree. Each cycle of the
    reference is compared with the candidate cycles at the same time, because a source can change the frequency with
    time. The number of cycles and each period can differ by 1%. The low and the high level of each cycle can differ
    by 3% of the reference peak. A level that lasts less than Ts / 1000 is a spike of the solver and does not count.
    The first 1% of the recording is the startup and has no check."""
    reference, candidate = _trace(reference), _trace(candidate)
    for name, (times, _) in (('reference', reference), ('candidate', candidate)):
        if times[0] > start or times[-1] < stop:
            raise ValueError(f'Supply full declared coverage in the {name} trace')
    start = start + .01 * (stop - start)
    values = _sample(reference, np.concatenate(([start], reference[0][(reference[0] > start) & (reference[0] < stop)], [stop])))
    least, most = float(values.min()), float(values.max())
    scale = max(abs(least), abs(most))
    low, high = least + .25 * (most - least), least + .75 * (most - least)
    if most - least > max(atol, .01 * scale):
        ref, cand = (_cycles(trace, start, stop, low, high, ts / 1000) for trace in (reference, candidate))
    else:
        ref = cand = np.empty((4, 0))
    counts = ref.shape[1], cand.shape[1]
    result = dict(policy='oscillator-cycles-v1', start=start, stop=stop, cycles=list(counts), levels=[low, high], checks={})
    if min(counts) < 10:
        return dict(result, passed=False)
    allowed = max(1, .01 * counts[0])
    checks = {'count': dict(error=abs(counts[0] - counts[1]), limit=allowed)}
    middle, at = ref[0] + ref[1] / 2, cand[0] + cand[1] / 2
    # The count check finds a cycle that the candidate does not have at one end of the recording.
    both = (middle >= at[0]) & (middle <= at[-1])
    if not both.any():
        return dict(result, passed=False)
    ref, middle = ref[:, both], middle[both]
    level = max(atol, .03 * scale)
    for name, row, limit in (('period', 1, .01 * ref[1]), ('low_level', 2, level), ('high_level', 3, level)):
        error, limit = abs(np.interp(middle, at, cand[row]) - ref[row]), np.broadcast_to(limit, middle.shape)
        worst = int(np.argmax(error / limit))
        checks[name] = dict(error=float(error[worst]), limit=float(limit[worst]), start=float(ref[0, worst]))
    for check in checks.values():
        check['passed'] = check['error'] <= check['limit']
    return dict(result, checks=checks, passed=all(check['passed'] for check in checks.values()))


def _unique_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f'Duplicate manifest key {key}')
        result[key] = value
    return result


def _number(value):
    if type(value) not in (int, float):
        raise ValueError('Use numeric policy values')
    return _finite(float(value))


def _manifest(data, version):
    policy = json.loads(data, object_pairs_hook=_unique_keys)
    if not isinstance(policy, dict) or set(policy) != {'start', 'stop', 'ts', 'signals'}:
        raise ValueError('Specify start, stop, ts and signals in the manifest')
    start, stop, ts = (_number(policy[key]) for key in ('start', 'stop', 'ts'))
    if version == 'transient-windowed-v1' and start != 0:
        raise ValueError('Declare startup at time zero for a complete transient comparison')
    signals = policy['signals']
    if not isinstance(signals, list) or not signals:
        raise ValueError('Declare at least one required signal')
    names, headers = set(), set()
    for signal in signals:
        required = {'name', 'unit', 'atol'}
        if not isinstance(signal, dict) or not required <= signal.keys() <= required | {'scale'}:
            raise ValueError('Specify name, unit, atol and optional scale for each signal')
        name, unit = signal['name'], signal['unit']
        if not all(isinstance(x, str) and x and x == x.strip() and x.isprintable() for x in (name, unit)):
            raise ValueError('Use nonempty, single-line signal names and units')
        header = f'{name} [{unit}]'
        if name in names or header in headers:
            raise ValueError(f'Duplicate signal {name}')
        names.add(name)
        headers.add(header)
        signal['column'] = header
        signal['atol'] = _number(signal['atol'])
        if 'scale' in signal:
            signal['scale'] = _number(signal['scale'])
    return start, stop, ts, signals


def _case_trace(data, signals):
    rows = csv.reader(io.StringIO(data.decode('utf-8'), newline=''), strict=True)
    header = next(rows, [])
    required = {'time', *(signal['column'] for signal in signals)}
    if len(header) != len(required) or set(header) != required or header[0] != 'time':
        raise ValueError('Use time and exactly the declared signal columns with their units')
    columns = [header.index(signal['column']) for signal in signals]
    times = []
    values = [[] for _ in signals]
    for row in rows:
        if len(row) != len(header):
            raise ValueError('Supply one value for each declared column')
        times.append(float(row[0]))
        for series, index in zip(values, columns):
            series.append(float(row[index]))
    return times, values


def compare_case(reference_path, candidate_path, manifest_path, *, policy='transient-windowed-v1'):
    """Compare every required signal and bind the report to the input bytes."""
    paths = {'reference': reference_path, 'candidate': candidate_path, 'manifest': manifest_path}
    pins = {}

    def load(name):
        path = paths[name]
        with open(path, 'rb') as stream:
            data = stream.read()
        pins[name] = dict(path=str(path), bytes=len(data), sha256=sha256(data).hexdigest())
        return data

    return compare_case_inputs(load, pins, policy=policy)


def compare_case_inputs(load, pins, *, policy):
    """Compare the same input bytes that the caller records in pins."""
    start, stop, ts, signals = _manifest(load('manifest'), policy)
    ref_times, ref_values = _case_trace(load('reference'), signals)
    cand_times, cand_values = _case_trace(load('candidate'), signals)
    observed = {}
    for signal, ref, cand in zip(signals, ref_values, cand_values):
        metrics = compare(zip(ref_times, ref), zip(cand_times, cand), start=start, stop=stop, ts=ts,
                          atol=signal['atol'], scale=signal.get('scale'), policy=policy)
        observed[signal['name']] = dict(unit=signal['unit'], **metrics)
    if policy == 'transient-windowed-v2':
        coverage = {'reference': ref_times[0] <= 0 <= ref_times[-1],
                    'candidate': cand_times[0] <= 0 <= cand_times[-1]}
        return dict(policy=policy, scope='transient_metrics_only',
                    passed=all(metrics['passed'] for metrics in observed.values()),
                    required_interval=[start, stop], coverage_scope='whole_declared_recording',
                    startup_compared=start == 0, startup_available=coverage,
                    startup_observed=start == 0 and all(coverage.values()),
                    startup_samples={'reference': 0 in ref_times, 'candidate': 0 in cand_times},
                    inputs=pins, signals=observed)
    return dict(policy=policy, scope='transient_metrics_only',
                passed=all(metrics['passed'] for metrics in observed.values()),
                required_interval=[start, stop], startup_observed=True,
                startup_samples={'reference': start in ref_times, 'candidate': start in cand_times},
                inputs=pins, signals=observed)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('reference')
    parser.add_argument('candidate')
    parser.add_argument('--manifest', required=True)
    parser.add_argument('--policy', choices=('transient-windowed-v1', 'transient-windowed-v2'),
                        default='transient-windowed-v1')
    args = parser.parse_args(argv)
    try:
        result = compare_case(args.reference, args.candidate, args.manifest, policy=args.policy)
    except (OSError, ValueError, OverflowError, csv.Error) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2, allow_nan=False))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())

"""Accept or reject original M6 analyses end to end, with several cases at a time.

Per case: import the unchanged author schematic and reopen it in core, run LTspice in batch on the
unchanged schematic, run the same analysis in GeckoCIRCUITS, compare every trace present in both
outputs (ac_compare.py for .ac, transient_compare.py for .tran), and append one JSON row. A failing case
is recorded and the batch continues.
Runs from WSL. Every file this command writes, including Windows temp and profile folders, stays
under --output-dir, which must be on a drive with at least 3 GB free (checked before each case).
The temporary folders are deleted when the batch ends.
"""
import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
import csv
from decimal import Decimal
import gzip
from hashlib import sha256
import io
import json
import math
import os
from pathlib import Path
import platform
import re
import resource
import shutil
import subprocess
import sys
import threading
import time
import zipfile

import numpy as np

from ac_compare import FLOORS, compare_case_inputs
from storage_guard import require_free_space
from transient_compare import _cycles, compare as compare_transient, compare_cycles

REPO = Path(__file__).resolve().parents[2]
EVIDENCE = Path('/mnt/d/codex-evidence/gecko-m6-20261124')
ARCHIVE = Path.home() / 'claude_wsl/gecko-verification/m6-evidence-20261124/LTspice_SMPS.zip'
INVENTORY = EVIDENCE / 'archive-import-batch-01' / 'combined-classification.json'
LTSPICE_STOCK = EVIDENCE / 'adi-ltspice-26_1_1' / 'stock' / 'lib'
TIERS = Path(__file__).with_name('tiers.csv')
PROFILE = 'ltspice-26.1.1-normal-27c-v1'
FREQUENCY_RTOL = 1e-12  # Same grid tolerance as the hand qualifications of ID106 to ID119.
TRANSIENT_POLICY = 'transient-windowed-v3'
# User decision on #228: the absolute tolerance of a transient case is this fraction of its largest
# compared reference voltage.
ATOL_FRACTION = 1e-6
STEPS_PER_PERIOD = 500  # A clock pulse of 2% of the period and a dead time need this. LTspice reduces its step at each edge instead.
LARGEST_STEP = 2.5e-6  # Seconds. A mains period of 20 ms gives 40 us, which is too long for the current zero crossing of a PFC (262, 263).
# User decision on #228: LTspice records these circuits with points more than one switching period apart, so a second
# LTspice run with a maximum step of Ts / 200 is their reference. The recording as authored stays in the case folder.
FINE_REFERENCE = {'333', '346'}
# User decision on #228: these circuits are free-running oscillators, where a small period error adds up. A trace that
# fails the comparison of time points passes if the period and the amplitude of its cycles agree.
OSCILLATORS = {'461', '462'}
# User decision on #228: the root sheet of these circuits declares no switching period. An averaged model does not
# switch, so its comparison period is 1/100 of the recording. The root voltages of 449 do not switch either.
# A circuit that sets its own frequency uses the median cycle of its LTspice recording. Gecko never supplies the
# period, so it cannot change its own limits.
NOT_SWITCHING = {'025', '200', '248', '249', '252', '253', '256', '257', '290', '291', '309', '313', '449'}
VARIABLE_FREQUENCY = {'027', '028', '029', '030', '225', '226', '227', '250', '447', '448'}
LEAST_CYCLES = 3  # A trace with fewer cycles does not give a period.
TIME_RTOL = 1e-12  # A first or last sample this close to a declared bound, relative to the stop time, is on it.


KEEP_PLAIN = 300_000  # Bytes. A larger case file is compressed.
JAVA = ('java', '-Xmx2g', '-Djava.awt.headless=true')  # The heap limit keeps parallel cases in the WSL memory.
# A case with too many samples then fails alone. Without this limit, one case used 15 GB and stopped WSL.
MEMORY_LIMIT = 6 * 2**30  # Bytes of each process.
# ponytail: one LTspice at a time. The timeout below stops each LTspice that started after its own start.
LTSPICE_LOCK = threading.Lock()


class StageError(Exception):
    def __init__(self, stage, message):
        super().__init__(message)
        self.stage = stage


def digest(path):
    with open(path, 'rb') as stream:
        return sha256(stream.read()).hexdigest()


def windows(path):
    return subprocess.run(['wslpath', '-w', str(path)], check=True, capture_output=True, text=True).stdout.strip()


def execute(stage, command, timeout, stdout=subprocess.PIPE, **options):
    try:
        return subprocess.run(command, stdout=stdout, stderr=subprocess.PIPE, text=True, errors='replace',
                              timeout=timeout, **options)
    except subprocess.TimeoutExpired:
        raise StageError(stage, f'timeout after {timeout} s') from None


# ---------------------------------------------------------------- stage 1: import and reopen

def import_case(ctx, source, model):
    def attempt(*options):
        result = execute('import', [*JAVA, f'-Djava.io.tmpdir={ctx["tmp"]}',
                                    '-cp', f'{ctx["harness"]}:{ctx["jar"]}', 'ImportAndParse',
                                    str(source), str(model), '--symbols', str(ctx['stock'] / 'sym'), *options],
                         ctx['timeout'])
        lines = [json.loads(line) for line in (result.stdout + result.stderr).splitlines() if line.startswith('{')]
        issues = [f'{item["code"]}: {item.get("message")}' for item in lines if 'code' in item]
        parsed = any(item.get('ipes_parse') == 'passed' for item in lines)
        if result.returncode == 0 and parsed:
            return None
        detail = issues[0] if issues else (result.stderr.strip().splitlines() or ['no diagnostic'])[-1]
        state = {1: 'import failed', 2: 'import partial'}.get(result.returncode, f'import exit {result.returncode}')
        return f'{state}: {detail}' if parsed or result.returncode else f'reopen failed: {detail}'

    author = ctx['author']
    roots = ('--source-root', str(author), '--source-root', str(author / 'Tof'),
             '--source-root', str(author / 'Tof' / 'Subcircuits'))
    diodes = ('--diode-library', str(ctx['stock'] / 'cmp' / 'standard.dio'), '--behavioural-sources', '--exponential-diodes')
    # The 26.1.1 profile admits AC input only, so a transient case takes the unprofiled route.
    # The importer reads the law flags only at the end of the command.
    failure = attempt(*roots, *diodes) if ctx['analysis'] == 'tran' else attempt(
        *roots, '--profile', PROFILE, '--bipolar-library', str(ctx['stock'] / 'cmp' / 'standard.bjt'),
        *diodes, '--bipolar-transistors')
    if failure is None:
        return []
    raise StageError('import', failure)


# ---------------------------------------------------------------- stage 2: LTspice batch

def ltspice_pids():
    listing = subprocess.run(['tasklist.exe', '/FI', 'IMAGENAME eq LTspice.exe', '/FO', 'CSV', '/NH'],
                             capture_output=True, text=True, errors='replace').stdout
    return {row[1] for row in csv.reader(io.StringIO(listing)) if len(row) > 1 and row[0] == 'LTspice.exe'}


def decode_log(data):
    return data.decode('utf-16-le' if b'\x00' in data[:64] else 'utf-8', errors='replace').lstrip('﻿')


def run_ltspice(ctx, source, folder):
    before = ltspice_pids()
    try:
        execute('ltspice', [str(ctx['ltspice']), '-b', windows(source)], ctx['timeout'],
                cwd=source.parent, env=ctx['windows_env'])
    except StageError:
        # ponytail: kills LTspice processes that appeared during this run; a concurrent foreign launch would die too.
        for pid in ltspice_pids() - before:
            subprocess.run(['taskkill.exe', '/PID', pid, '/F'], capture_output=True)
        raise
    folder.mkdir()
    for suffix in ('.raw', '.op.raw', '.net', '.log'):
        if source.with_suffix(suffix).exists():
            os.replace(source.with_suffix(suffix), folder / (source.stem + suffix))
    log = folder / (source.stem + '.log')
    text = decode_log(log.read_bytes()) if log.exists() else ''
    raw = folder / (source.stem + '.raw')
    if not raw.exists():
        errors = [line for line in text.splitlines() if 'error' in line.casefold() or 'cannot' in line.casefold()]
        raise StageError('ltspice', f'no RAW: {(errors or ["LTspice wrote no log"])[0]}')
    return raw, folder / (source.stem + '.net'), (text.splitlines() or [''])[0]


def read_raw(path):
    from spicelib import RawRead
    data = RawRead(str(path), verbose=False)
    if data.raw_params.get('Plotname') != 'AC Analysis' or 'complex' not in data.raw_params.get('Flags', ''):
        raise StageError('ltspice', f'RAW is not a complex AC plot: {data.raw_params.get("Plotname")}')
    if len(data.get_steps()) != 1:
        raise StageError('ltspice', 'stepped AC RAW is unsupported')
    names = data.get_trace_names()
    frequency = [value.real for value in data.get_trace(names[0]).get_wave().tolist()]
    return frequency, {name: data.get_trace(name).get_wave().tolist() for name in names[1:]}


# ---------------------------------------------------------------- stage 3 and trace mapping

def trace_key(name):
    """Normalise an LTspice or Gecko trace name: case-insensitive, `R§Load` style prefixes dropped."""
    kind, _, inner = name.partition('(')
    return f'{kind.casefold()}({":".join(part.split("§")[-1] for part in inner.rstrip(")").split(":")).casefold()})'


def is_internal(name):
    """LTspice-only subcircuit internals: any name with ':' except a port current Ix(xN:pin) of a root occurrence."""
    key = trace_key(name)
    return ':' in key and not re.fullmatch(r'ix\([^:]+:[^:]+\)', key)


def root_lines(netlist):
    """Lines of an LTspice netlist outside every .subckt, without comments and continuations."""
    depth = 0
    for line in netlist.splitlines():
        fields = line.split()
        if not fields or fields[0][0] in '*+;':
            continue
        label = fields[0].casefold()
        depth += label == '.subckt'
        depth -= label == '.ends'
        if depth == 0 and label != '.ends':
            yield line


def root_pins(netlist):
    """Root-level device pins of an LTspice netlist: {instance: [node per SPICE order]}."""
    return {fields[0].casefold().split('§')[-1]: [field.casefold() for field in fields[1:]]
            for fields in map(str.split, root_lines(netlist)) if not fields[0].startswith('.')}


def read_gecko(path):
    """Read an AcMain result. Each trace becomes complex values while the file is read.

    The [re, im] lists of all traces of a long sweep (090: 66 traces of 60001 points) need about 0.8 GB."""
    def compact(record):
        for key in record.keys() & {'voltageV', 'currentA', 'currentIntoChildA'}:
            record[key] = [complex(re, im) for re, im in record[key]]
        return record
    with path.open(errors='replace') as data:
        return json.load(data, object_hook=compact)


def gecko_traces(result, netlist):
    """Name Gecko AC observations with LTspice trace keys through the shared root-level device pins."""
    pins = root_pins(netlist)
    traces, conflicts = {}, []
    for group in result['groups']:
        nodes = set()
        for member in group['physicalMembers']:
            if member['occurrencePath'] or member['kind'] not in ('PRIMITIVE', 'PARENT_PIN'):
                continue
            row = pins.get(member['instance'].casefold(), [])
            if len(row) >= member['spiceOrder']:
                nodes.add(row[member['spiceOrder'] - 1])
        if len(nodes) > 1:
            conflicts.append(sorted(nodes))
        elif nodes and not group['ground'] and nodes != {'0'}:
            traces[f'v({nodes.pop()})'] = group['voltageV']
    for current in result['currents']:
        values = current['currentA']
        line = re.fullmatch(r'(.+) port ([12])', current['instance'])
        terminal = re.fullmatch(r'(.+) (collector|base|emitter)', current['instance'])
        if terminal:
            traces[trace_key(f'I{terminal[2][0]}({terminal[1]})')] = values
            # The import refuses a card with substrate parameters, so the law has no substrate current.
            traces[trace_key(f'Is({terminal[1]})')] = [0j] * len(values)
        elif line:
            # LTspice writes the four pin currents of T1 as Ia to Id. Pins c and d return the port currents.
            into, out = ('a', 'c') if line[2] == '1' else ('b', 'd')
            traces[trace_key(f'I{into}({line[1]})')] = values
            traces[trace_key(f'I{out}({line[1]})')] = [-value for value in values]
        else:
            traces.setdefault(trace_key(f'I({current["instance"]})'), values)
    for port in (result.get('hierarchy') or {}).get('ports', []):
        if not port['external']['occurrencePath']:
            key = trace_key(f'Ix({port["external"]["instance"]}:{port["internal"]["instance"]})')
            traces[key] = port['currentIntoChildA']
    if conflicts:
        raise StageError('compare', f'Gecko node maps to several LTspice nodes: {conflicts[0]}')
    return traces


# ---------------------------------------------------------------- stage 4: score

def unit(name):
    return 'V' if name.casefold().startswith('v(') else 'A'


SUFFIX = dict(t=1e12, g=1e9, meg=1e6, k=1e3, mil=25.4e-6, m=1e-3, u=1e-6, µ=1e-6, n=1e-9, p=1e-12, f=1e-15)


def spice_number(text):
    """Value of a literal SPICE number such as 4.7u or 100kHz. None for a parameter or an expression."""
    match = re.fullmatch(r'([-+]?\d*\.?\d+(?:e[-+]?\d+)?)(meg|mil|[tgkmuµnpf])?[a-zµ]*', text.casefold())
    # Decimal keeps 10u equal to 1e-05; a float product gives 9.999999999999999e-06.
    return float(Decimal(match[1]) * Decimal(repr(SUFFIX.get(match[2], 1)))) if match else None


# The reference error allowed in units of its own rounding step. The archive's worst measured is 1.9 steps.
RESOLUTION_STEPS = 4


def reference_resolution(netlist, frequency, reference):
    """Absolute current error that the LTspice reference cannot resolve, per trace and frequency.

    LTspice reports a capacitor current as jwC times the difference of its stored node voltages, and solves a
    voltage source current from the same terms. With a loop-opening 1 kF capacitor that difference is below
    double precision, so the reported current is a rounding grid of step wC * ulp(V). Only a root capacitor
    with a literal value, and a root voltage source that shares a node with one, get a resolution."""
    keyed = {trace_key(name): values for name, values in reference.items()}
    pins = root_pins(netlist)
    steps = {}
    for name, fields in pins.items():
        farad = spice_number(fields[2]) if name[0] == 'c' and len(fields) > 2 else None
        if farad is not None:
            volts = [keyed.get(f'v({node})') for node in fields[:2]]
            steps[name] = (set(fields[:2]) - {'0'}, [
                2 * math.pi * f * farad * math.ulp(max(abs(v[i]) if v else 0.0 for v in volts))
                for i, f in enumerate(frequency)])
    result = {}
    for name in reference:
        device = trace_key(name)[2:-1] if trace_key(name).startswith('i(') else None
        near = [step for nodes, step in ([steps[device]] if device in steps else
                [item for item in steps.values() if device in pins and device[0] == 'v'
                 and item[0] & set(pins[device][:2])])]
        if near:
            result[name] = [RESOLUTION_STEPS * max(points) for points in zip(*near)]
    return result


def ac_inputs(frequency, signals, values, resolution=None):
    """Build the ac_compare manifest and one CSV in its signed real/imag layout."""
    manifest = dict(analysis='.ac', frequencies_hz=frequency, signals=[
        dict(name=name, unit=unit(name), **({'resolution': resolution[name]} if name in (resolution or {}) else {}))
        for name in signals])
    stream = io.StringIO()
    writer = csv.writer(stream, lineterminator='\n')
    writer.writerow(['frequency'] + [f'{name} [{unit(name)}] {part}' for name in signals for part in ('real', 'imag')])
    for index, f in enumerate(frequency):
        writer.writerow([repr(f)] + [repr(getattr(values[name][index], part))
                                     for name in signals for part in ('real', 'imag')])
    return json.dumps(manifest).encode(), stream.getvalue().encode()


def score(frequency, reference, gecko_frequency, candidate, netlist=''):
    """Compare every reference trace that Gecko also produced.

    Returns (score fields, files to keep, failure message or None). A reference trace that Gecko lacks
    fails the case; LTspice-only subcircuit internals are listed and not compared."""
    # LTspice multiplies each point by a constant step, so its rounding error increases with the number of points.
    limit = max(FREQUENCY_RTOL, len(frequency) * sys.float_info.epsilon)
    if len(gecko_frequency) != len(frequency) or any(
            abs(g - r) > limit * r for g, r in zip(gecko_frequency, frequency)):
        raise StageError('compare', f'frequency grid differs: {len(gecko_frequency)} Gecko vs {len(frequency)} LTspice points')
    keyed = {trace_key(name): name for name in reference}
    internal = sorted(name for name in reference if is_internal(name))
    missing = sorted(name for name in reference if not is_internal(name) and trace_key(name) not in candidate)
    shared = sorted(name for name in reference if not is_internal(name) and trace_key(name) in candidate)
    row = dict(trace_count=len(shared), point_count=len(frequency), missing_in_gecko=missing,
               ltspice_only_internal=internal, gecko_only=sorted(set(candidate) - set(keyed)),
               worst_trace=None, worst_ratio=None, failing_traces=[])
    files = {}
    if shared:
        manifest, ref_csv = ac_inputs(frequency, shared, reference, reference_resolution(netlist, frequency, reference))
        _, cand_csv = ac_inputs(frequency, shared, {name: candidate[trace_key(name)] for name in shared})
        files = {'manifest.json': manifest, 'reference.csv': ref_csv, 'candidate.csv': cand_csv}
        metrics = compare_case_inputs(lambda name: files[dict(manifest='manifest.json', reference='reference.csv',
                                                              candidate='candidate.csv')[name]], {})
        files['compare.json'] = json.dumps(metrics, indent=2, allow_nan=False).encode()
        worst = max(metrics['signals'], key=lambda name: metrics['signals'][name]['worst']['limit_fraction'])
        row.update(worst_trace=worst, worst_ratio=metrics['signals'][worst]['worst']['limit_fraction'],
                   worst_frequency_hz=metrics['signals'][worst]['worst']['frequency_hz'],
                   failing_traces=sorted(name for name, item in metrics['signals'].items() if not item['passed']),
                   reference_unresolved={name: item['reference_unresolved'] for name, item in metrics['signals'].items()
                                         if item['reference_unresolved']})
    failure = None
    if missing:
        failure = f'Gecko lacks {len(missing)} LTspice traces: {", ".join(missing[:5])}'
    elif not shared:
        failure = 'no trace present in both outputs'
    elif row['failing_traces']:
        failure = (f'{len(row["failing_traces"])} of {len(shared)} traces exceed 3%: '
                   f'worst {row["worst_trace"]} at {row["worst_ratio"]:.4g} x limit')
    return row, files, failure


# ---------------------------------------------------------------- transient

def transient_window(directive):
    """Recording interval (start, stop) in seconds of `.tran [Tstep] Tstop [Tstart [dTmax]] [modifiers]`."""
    numbers = []
    for field in directive.split()[1:]:
        value = spice_number(field)
        if value is None:
            break
        numbers.append(value)
    if not numbers or any(spice_number(f) is None and not f.isalpha() for f in directive.split()[1:]):
        raise StageError('declare', f'the transient times are not literal numbers: {directive}')
    stop = numbers[0] if len(numbers) == 1 else numbers[1]
    return (numbers[2] if len(numbers) > 2 else 0.0), stop


def switching_period(netlist):
    """Switching period in seconds that the root sheet declares, and where it comes from.

    A root parameter `ts` or `tsw`, else `1/fsw` or `1/fs`, else the smallest period of a root PULSE or SINE source.
    Only literal numbers count. A schematic that declares none fails, except the circuits that `case_period` names."""
    parameters, periods = {}, []
    for line in root_lines(netlist):
        if line.split()[0].casefold() == '.param':
            for name, text in re.findall(r'(\w+)\s*=\s*\{?([^\s{}]+)', line):
                parameters.setdefault(name.casefold(), spice_number(text))
        for arguments in re.findall(r'(?i)\bPULSE\s*\(([^)]*)\)', line):
            fields = arguments.replace(',', ' ').split()
            period = spice_number(fields[6]) if len(fields) > 6 else None
            if period:
                periods.append((period, 'PULSE of ' + line.split()[0].casefold().split('§')[-1]))
        for arguments in re.findall(r'(?i)\bSINE?\s*\(([^)]*)\)', line):
            fields = arguments.replace(',', ' ').split()
            frequency = spice_number(fields[2]) if len(fields) > 2 else None
            if frequency:
                periods.append((1 / frequency, 'SINE of ' + line.split()[0].casefold().split('§')[-1]))
    for name, inverse in (('ts', False), ('tsw', False), ('fsw', True), ('fs', True)):
        if parameters.get(name):
            return (1 / parameters[name] if inverse else parameters[name]), f'.param {name}'
    if periods:
        return min(periods)
    raise StageError('declare', 'the root sheet declares no switching period (ts, tsw, fsw, fs, or a PULSE or SINE period)')


def recorded_period(times, reference, window):
    """Median cycle in seconds of the LTspice recording: the median of the traces, each with its own median cycle.

    A cycle starts when a root voltage rises through 75% of its range, after it was below 25%. The first 1% of the
    recording is the startup and does not count."""
    start, stop = window
    times = on_bounds(times, start, stop)
    keep = np.append(True, np.diff(times) > 0)
    times, start, medians = times[keep], start + .01 * (stop - start), []
    for name in reference:
        if unit(name) != 'V' or is_internal(name):
            continue
        values = np.asarray(reference[name], float)[keep]
        settled = values[times >= start]
        least, most = settled.min(), settled.max()
        if most - least > .01 * max(abs(least), abs(most)):
            periods = _cycles((times, values), start, stop, least + .25 * (most - least), least + .75 * (most - least), 0)[1]
            if len(periods) >= LEAST_CYCLES:
                medians.append(float(np.median(periods)))
    if not medians:
        raise StageError('declare', f'no reference voltage has {LEAST_CYCLES} cycles, so the recording gives no switching period')
    return float(np.median(medians))


def case_period(case, netlist, window, times, reference):
    """Switching period in seconds of one case, and where it comes from."""
    if case in NOT_SWITCHING:
        return (window[1] - window[0]) / 100, 'no switching: 1/100 of the recording'
    if case in VARIABLE_FREQUENCY:
        return recorded_period(times, reference, window), 'median cycle of the LTspice recording'
    return switching_period(netlist)


def edge_tolerance(directive, ts):
    """Time in seconds that an edge can move (user decision on #206): two steps of the reference, at most Ts / 100.

    The step is dTmax of the `.tran` directive. Without dTmax, only Ts / 100 applies."""
    fields = [spice_number(field) for field in directive.split()[1:5]]
    step = fields[3] if len(fields) > 3 else None
    return min(2 * step, ts / 100) if step else ts / 100


def fine_directive(directive, ts):
    """The `.tran` directive with a maximum LTspice step of Ts / 200. Two of these steps are the largest edge tolerance."""
    start, stop = transient_window(directive)
    modifiers = [field for field in directive.split()[1:] if spice_number(field) is None]
    return ' '.join(['.tran 0', repr(stop), repr(start), repr(ts / 200), *modifiers])


def fine_netlist(netlist, ts):
    """The netlist with its one `.tran` directive replaced by `fine_directive`, and that directive."""
    found = re.findall(r'(?im)^\.tran\b.*$', netlist)
    if len(found) != 1:
        raise StageError('ltspice', f'a finer reference needs one .tran directive, not {len(found)}')
    fine = fine_directive(found[0], ts)
    return netlist.replace(found[0], fine), fine


def gecko_step(ts):
    """Largest Gecko step in seconds for a switching period."""
    return min(ts / STEPS_PER_PERIOD, LARGEST_STEP)


def read_transient_raw(path):
    """Times and traces of a transient RAW file. The traces stay in the file: a long run has more than 1 GB."""
    with open(path, 'rb') as stream:
        head = stream.read(1 << 20)
    marker = 'Binary:\n'.encode('utf-16-le')
    if marker not in head:
        raise StageError('ltspice', 'RAW has no binary section')
    size = head.index(marker) + len(marker)
    lines = head[:size].decode('utf-16-le').split('\n')
    fields = dict(line.split(':', 1) for line in lines if ':' in line and not line.startswith('\t'))
    flags = fields['Flags'].split()
    if fields['Plotname'].strip() != 'Transient Analysis':
        raise StageError('ltspice', f'RAW is not a transient plot: {fields["Plotname"].strip()}')
    if 'stepped' in flags:
        raise StageError('ltspice', 'stepped transient RAW is unsupported')
    if 'fastaccess' in flags or 'complex' in flags:
        raise StageError('ltspice', f'RAW layout is unsupported: {" ".join(flags)}')
    names = [line.split('\t')[2] for line in lines if line.startswith('\t')]
    columns = np.dtype([(str(index), '<f8' if index == 0 or 'double' in flags else '<f4') for index in range(len(names))])
    data = np.memmap(path, columns, 'r', size, (int(fields['No. Points']),))
    # LTspice marks some compressed points with a negative time. The times count from the start of the recording.
    times = float(fields.get('Offset') or 0) + abs(data['0'])
    return times, {name: data[str(index)] for index, name in enumerate(names) if index}


def gate_pins(name, pins):
    """Pins of the source that the importer makes for one output of an LTspice A device: `BA1_Q` or `BA1_NQ` of `A1`."""
    gate = re.fullmatch(r'b(a.*)_(n?q)', name)
    nodes = pins.get(gate[1], []) if gate else []
    return [nodes[6 if gate[2] == 'q' else 5], nodes[7]] if len(nodes) > 7 else []


def label_nodes(terminals, netlist):
    """Map each Gecko terminal label to its LTspice node through root devices of the same name.

    `terminals` is {component: [label per terminal]} from RunTransient, the first terminals in SPICE order."""
    # ponytail: assumes Gecko keeps the SPICE pin order on a component that keeps its instance name.
    # A wrong order shows as a label on several nodes and fails the case.
    pins = root_pins(netlist)
    found = defaultdict(set)
    for name, labels in terminals.items():
        key = name.casefold()
        for label, node in zip(labels, pins.get(key) or gate_pins(key, pins)):
            if label:
                found[label].add(node)
    conflicts = sorted(sorted(nodes) for nodes in found.values() if len(nodes) > 1)
    if conflicts:
        raise StageError('compare', f'Gecko node maps to several LTspice nodes: {conflicts[0]}')
    return {label: nodes.pop() for label, nodes in found.items()}


def read_gecko_signals(path, labels):
    """Recorded `V_<label>` signals of RunTransient, named with LTspice trace keys. The values stay in the file."""
    with open(path, 'rb') as stream:
        count, *header = stream.readline().decode().rstrip('\n').split(',')
        count, start = int(count), stream.tell()
    # A net that only blocks connect has no device. Both tools give it the name of its flag. `N<number>` is generated.
    nodes = [labels.get(name[2:]) or (not re.fullmatch(r'N\d+', name[2:]) and name[2:].casefold())
             if name.startswith('V_') else None for name in header]
    column = lambda index: np.memmap(path, '>f4', 'r', start + 8 * count + 4 * count * index, (count,))
    return (np.fromfile(path, '>f8', count, offset=start).astype(float),
            {f'v({node})': column(index) for index, node in enumerate(nodes) if node})


def on_bounds(times, start, stop):
    """Move a first or last sample that differs from a declared bound only by rounding onto the bound."""
    times = np.array(times, float)
    for index, bound in ((0, start), (-1, stop)):
        if len(times) and abs(times[index] - bound) <= TIME_RTOL * stop:
            times[index] = bound
    return times


def metric_ratios(metrics):
    """(error / limit, metric name) for every check of one transient signal."""
    if metrics.get('cycles', {}).get('checks'):
        return [(item['error'] / item['limit'], f'cycle {name}') for name, item in metrics['cycles']['checks'].items()]
    checks = [('peak', metrics['peak'])] + [(f'full {name}', item) for name, item in metrics['full'].items()]
    checks += [(f'{row["duration"]:g} s window {name}', item)
               for row in metrics['sliding'] for name, item in row['worst'].items()]
    if metrics['edges']['worst']:
        checks.append(('edge timing', metrics['edges']['worst']))
    return [((item['error'] / item['limit'] if item['limit'] else math.inf if item['error'] else 0.0), name)
            for name, item in checks]


def score_transient(times, reference, gecko_times, candidate, window, ts, tolerance, oscillator=False):
    """Compare every reference node voltage that Gecko also recorded, on the declared window.

    Returns (score fields, files to keep, failure message or None). Gecko records no branch current in
    transient, so reference currents are listed and not compared (user decision on #228). A reference
    voltage that Gecko lacks fails the case; LTspice-only subcircuit internals are listed and not compared.
    In an oscillator, a trace that fails at its time points is compared cycle by cycle."""
    start, stop = window
    times, gecko_times = on_bounds(times, start, stop), on_bounds(gecko_times, start, stop)
    voltages = [name for name in reference if unit(name) == 'V' and not is_internal(name)]
    shared = sorted(name for name in voltages if trace_key(name) in candidate)
    missing = sorted(set(voltages) - set(shared))
    keys = {trace_key(name) for name in reference}
    row = dict(trace_count=len(shared), point_count=len(times), missing_in_gecko=missing,
               ltspice_only_internal=sorted(name for name in reference if is_internal(name)),
               currents_not_recorded=sorted(name for name in reference if unit(name) == 'A' and not is_internal(name)),
               gecko_only=sorted(set(candidate) - keys), worst_trace=None, worst_ratio=None, failing_traces=[],
               policy=TRANSIENT_POLICY, window=[start, stop], edge_tolerance=tolerance)
    files = {}
    if shared:
        atol = ATOL_FRACTION * float(max(abs(np.asarray(reference[name])).max() for name in shared))
        try:
            signals = {name: compare_transient((times, np.asarray(reference[name])), (gecko_times, np.asarray(candidate[trace_key(name)])),
                                               start=start, stop=stop, ts=ts, atol=atol, policy=TRANSIENT_POLICY,
                                               edge_tolerance=tolerance)
                       for name in shared}
            for name in shared if oscillator else ():
                if not signals[name]['passed']:
                    cycles = compare_cycles((times, np.asarray(reference[name])), (gecko_times, np.asarray(candidate[trace_key(name)])),
                                            start=start, stop=stop, ts=ts, atol=atol)
                    signals[name].update(cycles=cycles, passed=cycles['passed'])
        except ValueError as error:
            raise StageError('compare', str(error)) from None
        files['compare.json'] = json.dumps(dict(policy=TRANSIENT_POLICY, start=start, stop=stop, ts=ts,
                                                absolute_tolerance=atol, signals=signals), indent=2,
                                           allow_nan=False).encode()
        worst = {name: max(metric_ratios(metrics)) for name, metrics in signals.items()}
        name = max(worst, key=worst.get)
        row.update(worst_trace=name, worst_ratio=worst[name][0], worst_metric=worst[name][1], absolute_tolerance=atol,
                   failing_traces=sorted(name for name, metrics in signals.items() if not metrics['passed']),
                   cycle_traces=sorted(name for name, metrics in signals.items() if 'cycles' in metrics),
                   missing_edges={name: len(metrics['edges']['missing']) for name, metrics in signals.items()
                                  if metrics['edges']['missing']})
    failure = None
    if missing:
        failure = f'Gecko lacks {len(missing)} LTspice traces: {", ".join(missing[:5])}'
    elif not shared:
        failure = 'no trace present in both outputs'
    elif row['failing_traces']:
        failure = (f'{len(row["failing_traces"])} of {len(shared)} traces fail {TRANSIENT_POLICY}: '
                   f'worst {row["worst_trace"]} at {row["worst_ratio"]:.4g} x limit ({row["worst_metric"]})')
    return row, files, failure


def run_transient(ctx, folder, model, directive, raw, net, row):
    """Stages declare, gecko and compare of one transient case."""
    netlist = net.read_text(encoding='utf-8', errors='replace')
    window = transient_window(directive)
    times, reference = read_transient_raw(raw)
    ts, origin = case_period(row['id'], netlist, window, times, reference)
    step = gecko_step(ts)
    row.update(switching_period=ts, switching_period_origin=origin, gecko_step=step)

    signals, terminals = folder / 'gecko-tran.bin', folder / 'gecko-terminals.json'
    size = 4 * sum(unit(name) == 'V' for name in reference) * (window[1] - window[0]) / step
    try:
        require_free_space(folder, int(size))
    except RuntimeError as error:
        raise StageError('gecko', str(error)) from None
    result = execute('gecko', [*JAVA, f'-Djava.io.tmpdir={ctx["tmp"]}',
                               '-cp', ':'.join(map(str, (ctx['harness'], ctx['jar'], *ctx['ejml']))), 'RunTransient',
                               str(model), str(signals), str(terminals), repr(step)], ctx['timeout'])
    if result.returncode:
        raise StageError('gecko', (result.stderr.strip().splitlines() or [f'exit {result.returncode}'])[0])
    row['raw_sha256']['gecko_signals'] = digest(signals)
    gecko_times, candidate = read_gecko_signals(signals, label_nodes(json.loads(terminals.read_text()), netlist))
    return score_transient(times, reference, gecko_times, candidate, window, ts, edge_tolerance(directive, ts),
                           oscillator=row['id'] in OSCILLATORS)


# ---------------------------------------------------------------- one case, one row

def compress(folder):
    for path in [p for p in folder.rglob('*') if p.is_file() and p.suffix != '.gz' and p.stat().st_size > KEEP_PLAIN]:
        with path.open('rb') as plain, gzip.open(f'{path}.gz', 'wb', compresslevel=6) as packed:
            shutil.copyfileobj(plain, packed)
        path.unlink()


def run_case(ctx, case):
    started = time.monotonic()
    folder = ctx['out'] / 'cases' / case['id']
    folder.mkdir(parents=True)
    source = ctx['author'] / case['archive_path']
    row = dict(id=case['id'], archive_path=case['archive_path'], analysis=case['directive'],
               source_sha256=digest(source), commit=ctx['commit'], tool_versions=dict(ctx['versions']),
               raw_sha256={}, trace_count=0, point_count=0, worst_trace=None, worst_ratio=None,
               verdict='failed', stage=None, message=None, device_models=[])
    try:
        if row['source_sha256'] != case['sha256']:
            raise StageError('import', 'source hash differs from the archive inventory')
        model = folder / 'model.ipes'
        row['device_models'] = import_case(ctx, source, model)
        row['raw_sha256']['ipes'] = digest(model)

        with LTSPICE_LOCK:
            raw, net, version = run_ltspice(ctx, source, folder / 'ltspice')
            directive = case['directive']
            if ctx['analysis'] == 'tran' and case['id'] in FINE_REFERENCE:
                netlist = net.read_text(encoding='utf-8', errors='replace')
                netlist, directive = fine_netlist(netlist, switching_period(netlist)[0])
                fine = source.with_name(f'{source.stem} - fine.net')
                fine.write_text(netlist, encoding='utf-8')
                raw, net, version = run_ltspice(ctx, fine, folder / 'ltspice-fine')
                row['reference_directive'] = directive
        row['tool_versions']['ltspice'] = version
        row['raw_sha256']['ltspice_raw'] = digest(raw)
        if ctx['analysis'] == 'tran':
            scored, files, failure = run_transient(ctx, folder, model, directive, raw, net, row)
            row.update(scored)
            for name, data in files.items():
                (folder / name).write_bytes(data)
            if failure:
                raise StageError('compare', failure)
            row['verdict'] = 'accepted'
            return row
        frequency, reference = read_raw(raw)

        answer = folder / 'gecko-ac.json'
        try:
            with answer.open('wb') as output:  # The text of a long sweep does not go through this process.
                result = execute('gecko', [*JAVA, f'-Djava.io.tmpdir={ctx["tmp"]}', '-cp', str(ctx['jar']),
                                           'gecko.core.ac.AcMain', str(model)], ctx['timeout'], stdout=output)
            if result.returncode:
                raise StageError('gecko', (result.stderr.strip().splitlines() or [f'exit {result.returncode}'])[0])
        except StageError:
            answer.unlink()  # An incomplete result is not evidence.
            raise
        row['raw_sha256']['gecko_json'] = digest(answer)
        gecko = read_gecko(answer)
        row['tool_versions']['java'] = gecko['metadata'].get('javaVersion')
        row['gecko_revision'] = gecko['metadata'].get('executionRevision')

        netlist = net.read_text(encoding='utf-8', errors='replace')
        candidate = gecko_traces(gecko, netlist)
        scored, files, failure = score(frequency, reference, gecko['frequencyHz'], candidate, netlist)
        row.update(scored)
        for name, data in files.items():
            (folder / name).write_bytes(data)
        if failure:
            raise StageError('compare', failure)
        row['verdict'] = 'accepted'
        # The model and the RAW file give these two again. Their size filled the drive.
        for name in ('gecko-ac.json', 'reference.csv'):
            (folder / name).unlink()
    except StageError as error:
        row.update(stage=error.stage, message=str(error))
    except Exception as error:  # A defect in one case's data must not stop the batch.
        row.update(stage='harness', message=f'{type(error).__name__}: {error}')
    finally:
        compress(folder)
        row['elapsed_seconds'] = round(time.monotonic() - started, 3)
        (folder / 'row.json').write_text(json.dumps(row, indent=2, allow_nan=False))
    return row


# ---------------------------------------------------------------- summary

def cause(message):
    """Normalise a failure message so cases with the same cause group together."""
    text = re.sub(r'\S*[\\/][^"\n]*?\.(?:asc|asy|lib|sub|inc|net|ipes|raw|cir)\b', '<file>', message or '', flags=re.I)
    text = re.sub(r'\b[VI]x?\([^)]*\)', '<trace>', text, flags=re.I)
    text = re.sub(r'<trace>(?:, <trace>)+', '<trace>', text)
    text = re.sub(r'\[[^\]]*\]', '[]', text)
    return re.sub(r'(?<![A-Za-z])[-+]?\d+(?:\.\d+)?(?:e[-+]?\d+)?', '#', text, flags=re.I).strip()


def summarize(rows, stopped=None):
    accepted = [row['id'] for row in rows if row['verdict'] == 'accepted']
    groups = defaultdict(list)
    for row in rows:
        if row['verdict'] != 'accepted':
            groups[(row['stage'], cause(row['message']))].append(row['id'])
    ordered = sorted(groups.items(), key=lambda item: (-len(item[1]), item[0]))
    return dict(cases=len(rows), accepted=accepted, stopped=stopped,
                failed_by_stage=dict(Counter(row['stage'] for row in rows if row['verdict'] != 'accepted')),
                failure_groups=[dict(stage=stage, cause=text, count=len(ids), ids=ids)
                                for (stage, text), ids in ordered])


def markdown(summary, rows):
    lines = [f'# M6 batch acceptance', '', f'Cases: {summary["cases"]}. Accepted: {len(summary["accepted"])}.', '']
    if summary['stopped']:
        lines += [f'**Stopped early:** {summary["stopped"]}', '']
    lines += ['Accepted ids: ' + (', '.join(summary['accepted']) or 'none'), '',
              '| Stage | Cause | Cases | Ids |', '|---|---|---:|---|']
    lines += [f'| {g["stage"]} | {g["cause"].replace("|", "/")} | {g["count"]} | {", ".join(g["ids"])} |'
              for g in summary['failure_groups']]
    lines += ['', '| Id | Verdict | Stage | Traces | Points | Worst trace | Worst ratio | Message |',
              '|---|---|---|---:|---:|---|---:|---|']
    for row in rows:
        ratio = '' if row['worst_ratio'] is None else f'{row["worst_ratio"]:.3g}'
        lines.append(f'| {row["id"]} | {row["verdict"]} | {row["stage"] or ""} | {row["trace_count"]} | '
                     f'{row["point_count"]} | {row["worst_trace"] or ""} | {ratio} | '
                     f'{(row["message"] or "").replace("|", "/")[:160]} |')
    return '\n'.join(lines) + '\n'


# ---------------------------------------------------------------- batch

def select(inventory, analysis, ids):
    prefix = '.' + analysis
    if ids in ('A', 'B', 'C'):
        with TIERS.open(newline='', encoding='utf-8') as stream:
            wanted = {int(row['id']) for row in csv.DictReader(stream) if row['tier'] == ids and row['type'] == prefix}
    else:
        wanted = None if ids == 'all' else {int(value) for value in ids.split(',')}
    cases = []
    for item in inventory:
        directives = [d for d in item['original_analyses'] if d.split()[0].casefold() == prefix]
        if directives and (wanted is None or int(item['id']) in wanted):
            cases.append(dict(item, directive=directives[0]))
    return cases


def prepare(args):
    out = args.output_dir.resolve()
    if str(out).casefold().startswith('/mnt/c'):
        raise RuntimeError('Write outputs to D:, never C:')
    out.mkdir(parents=True)
    require_free_space(out)
    author, harness, tmp = out / 'author', out / 'harness', out / 'tmp'
    with zipfile.ZipFile(args.archive) as archive:
        archive.extractall(author)
    roaming, local, temp = (out / 'windows' / name for name in ('roaming', 'local', 'temp'))
    for folder in (harness, tmp, roaming, local, temp):
        folder.mkdir(parents=True)
    subprocess.run(['javac', '-d', str(harness), '-cp', str(args.jar), str(Path(__file__).with_name('ImportAndParse.java')),
                    str(Path(__file__).with_name('RunTransient.java'))], check=True)
    stock = args.ltspice_stock
    search = lambda *last: ';'.join(windows(p) for p in (author, author / 'Tof' / 'Subcircuits', *last))
    now = int(time.time())
    # LTspice reads %APPDATA%\LTspice.ini. `-ini` makes 26.1.1 open the ini as a document and never exit.
    (roaming / 'LTspice.ini').write_text(
        '[Options]\r\nLastRunVersion=26.1.1\r\nHighestRunVersion=26.1.1\r\nCaptureAnalytics=false\r\n'
        f'LastWebUpdateTime={now}\r\nLastWebUpdateQuery={now}\r\n'
        f'SymbolSearchPath={search(stock / "sym")}\r\nLibrarySearchPath={search(stock / "sub")}\r\n'
        'AutoDeleteRawFiles=0\r\nUseRawTempDir=false\r\n')
    env = dict(os.environ, TEMP=str(temp), TMP=str(temp), APPDATA=str(roaming), LOCALAPPDATA=str(local))
    env['WSLENV'] = ':'.join(filter(None, [os.environ.get('WSLENV'), 'TEMP/p:TMP/p:APPDATA/p:LOCALAPPDATA/p']))
    git = lambda *command: subprocess.run(['git', '-C', str(REPO), *command], capture_output=True, text=True).stdout.strip()
    commit = git('rev-parse', 'HEAD') + ('-dirty' if git('status', '--porcelain', '--untracked-files=no') else '')
    from importlib.metadata import version
    versions = dict(python=platform.python_version(), spicelib=version('spicelib'),
                    gecko_core_jar_sha256=digest(args.jar), ltspice_exe_sha256=digest(args.ltspice))
    ejml = sorted(path for path in args.ejml.glob('**/*.jar') if 'sources' not in path.name)
    if args.analysis == 'tran' and not ejml:
        raise RuntimeError(f'No EJML jar in {args.ejml}. Build the core module once.')
    return dict(out=out, author=author, harness=harness, tmp=tmp, jar=args.jar.resolve(), ejml=ejml, stock=stock,
                ltspice=args.ltspice, timeout=args.timeout, windows_env=env, commit=commit, versions=versions,
                analysis=args.analysis)


def run_batch(ctx, cases, jobs, run=run_case):
    """Run the cases in parallel. Returns the rows in case order and the reason of an early stop, or None."""
    rows, stopped = {}, []

    def guarded(case):
        if not stopped:
            try:
                require_free_space(ctx['out'])
            except RuntimeError as error:
                stopped.append(str(error))
        return None if stopped else run(ctx, case)

    with (ctx['out'] / 'results.jsonl').open('a', encoding='utf-8') as results, ThreadPoolExecutor(jobs) as pool:
        for done in as_completed([pool.submit(guarded, case) for case in cases]):
            row = done.result()
            if row is None:
                continue
            rows[row['id']] = row
            results.write(json.dumps(row, allow_nan=False) + '\n')
            results.flush()
            print(f'[{len(rows)}/{len(cases)}] {row["id"]} {row["verdict"]} {row["stage"] or ""} '
                  f'{row["message"] or ""}'[:200], flush=True)
    return [rows[case['id']] for case in cases if case['id'] in rows], stopped[0] if stopped else None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--analysis', choices=['ac', 'tran'], required=True)
    parser.add_argument('--ids', required=True, help='"all", a tier of tiers.csv (A, B, C), or comma-separated archive ids, e.g. 106,113')
    parser.add_argument('--output-dir', type=Path, required=True, help='new folder on D:')
    parser.add_argument('--timeout', type=int, default=300, help='seconds per stage')
    parser.add_argument('--jobs', type=int, default=3, help='cases at a time, each with a JVM of at most 2 GB')
    parser.add_argument('--inventory', type=Path, default=INVENTORY)
    parser.add_argument('--archive', type=Path, default=ARCHIVE)
    parser.add_argument('--jar', type=Path,
                        default=REPO / 'src/modules/gecko-simulation-core/target/gecko-simulation-core-1.0-SNAPSHOT.jar')
    parser.add_argument('--ejml', type=Path, default=Path.home() / '.m2/repository/org/ejml',
                        help='folder of the EJML jars, which the sparse solver of a transient run needs')
    parser.add_argument('--ltspice', type=Path, default=EVIDENCE / 'adi-ltspice-26_1_1' / 'portable' / 'LTspice.exe')
    parser.add_argument('--ltspice-stock', type=Path, default=LTSPICE_STOCK)
    args = parser.parse_args(argv)
    cases = select(json.loads(args.inventory.read_text(encoding='utf-8')), args.analysis, args.ids)
    if not cases:
        parser.error('no matching case')
    resource.setrlimit(resource.RLIMIT_DATA, (MEMORY_LIMIT, MEMORY_LIMIT))
    ctx = prepare(args)
    rows, stopped = run_batch(ctx, cases, args.jobs)
    summary = summarize(rows, stopped)
    (ctx['out'] / 'summary.json').write_text(json.dumps(summary, indent=2))
    (ctx['out'] / 'summary.md').write_text(markdown(summary, rows))
    for folder in ('tmp', 'windows'):
        shutil.rmtree(ctx['out'] / folder, ignore_errors=True)
    print(json.dumps({key: summary[key] for key in ('cases', 'accepted', 'failed_by_stage', 'stopped')}))
    return 0 if len(summary['accepted']) == len(cases) else 1


if __name__ == '__main__':
    sys.exit(main())

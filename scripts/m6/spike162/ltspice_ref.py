"""Spike #162: run unchanged archive schematics in LTspice batch and dump their RAW traces to CSV.

Invocation and ini handling copied from scripts/m6/accept.py (sibling worktree, issue #198).
Everything Windows writes stays under OUT (D:), never C:.
"""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import zipfile

OUT = Path('/mnt/d/claude-m6/spike-162')
EVIDENCE = Path('/mnt/d/codex-evidence/gecko-m6-20261124/adi-ltspice-26_1_1')
LTSPICE = EVIDENCE / 'portable' / 'LTspice.exe'
STOCK = EVIDENCE / 'stock' / 'lib'
ARCHIVE = Path.home() / 'claude_wsl/gecko-verification/m6-evidence-20261124/LTspice_SMPS.zip'


def windows(path):
    return subprocess.run(['wslpath', '-w', str(path)], check=True, capture_output=True, text=True).stdout.strip()


def environment():
    if shutil.disk_usage(OUT).free < 3_000_000_000:
        sys.exit('Storage guard: less than 3 GB free on D:')
    author = OUT / 'author'
    if not author.exists():
        with zipfile.ZipFile(ARCHIVE) as archive:
            archive.extractall(author)
    roaming, local, temp = (OUT / 'windows' / name for name in ('roaming', 'local', 'temp'))
    for folder in (roaming, local, temp):
        folder.mkdir(parents=True, exist_ok=True)
    search = lambda *last: ';'.join(windows(p) for p in (author, author / 'Tof' / 'Subcircuits', *last))
    now = int(time.time())
    (roaming / 'LTspice.ini').write_text(
        '[Options]\r\nLastRunVersion=26.1.1\r\nHighestRunVersion=26.1.1\r\nCaptureAnalytics=false\r\n'
        f'LastWebUpdateTime={now}\r\nLastWebUpdateQuery={now}\r\n'
        f'SymbolSearchPath={search(STOCK / "sym")}\r\nLibrarySearchPath={search(STOCK / "sub")}\r\n'
        'AutoDeleteRawFiles=0\r\nUseRawTempDir=false\r\n')
    env = dict(os.environ, TEMP=str(temp), TMP=str(temp), APPDATA=str(roaming), LOCALAPPDATA=str(local))
    env['WSLENV'] = ':'.join(filter(None, [os.environ.get('WSLENV'), 'TEMP/p:TMP/p:APPDATA/p:LOCALAPPDATA/p']))
    return author, env


def run(relative):
    author, env = environment()
    source = author / relative
    subprocess.run([str(LTSPICE), '-b', windows(source)], cwd=source.parent, env=env, timeout=300,
                    capture_output=True)
    raw = source.with_suffix('.raw')
    if not raw.exists():
        sys.exit(f'LTspice wrote no RAW for {relative}')
    return raw


def dump(raw, csv_path):
    from spicelib import RawRead
    data = RawRead(str(raw), verbose=False)
    names = data.get_trace_names()
    columns = [[abs(v) for v in data.get_trace(names[0]).get_wave()]]  # LTspice stores time with a sign flag
    columns += [list(data.get_trace(name).get_wave()) for name in names[1:]]
    with open(csv_path, 'w') as stream:
        stream.write(','.join(names) + '\n')
        for row in zip(*columns):
            stream.write(','.join(repr(float(v)) for v in row) + '\n')
    return names


if __name__ == '__main__':
    relative, csv_path = sys.argv[1], Path(sys.argv[2])
    print(dump(run(relative), csv_path))

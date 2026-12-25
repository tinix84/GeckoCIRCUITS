"""Read-only disk guard shared by the M6 commands."""

from pathlib import Path
import shutil

FLOOR = 3_000_000_000
CASE_RESERVE = 512_000_000
DIRTY_RESERVE = 32_000_000


def require_free_space(path, reserve=0):
    """Free bytes of the drive that holds path. Stop when they are under the floor plus the reserve."""
    folder = Path(path).resolve()
    while not folder.exists() and folder != folder.parent:
        folder = folder.parent
    free = shutil.disk_usage(folder).free
    if free < FLOOR + reserve:
        raise RuntimeError(f'Storage guard: {free} bytes free under {folder}, need {FLOOR} plus {reserve} reserve. '
                           'No next case may start.')
    return free


def directory_bytes(directory):
    return sum(path.stat().st_size for path in Path(directory).rglob('*') if path.is_file())

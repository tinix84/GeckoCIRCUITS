"""Storage admission tests; no files or simulation processes are created."""

from collections import namedtuple
from tempfile import TemporaryDirectory
from unittest import TestCase, main
from unittest.mock import Mock, patch
from pathlib import Path

import batch
from storage_guard import CASE_RESERVE, FLOOR, require_free_space

Usage = namedtuple('Usage', 'total used free')


class StorageAdmissionTest(TestCase):
    def test_floor_applies_to_the_drive_of_the_run_only(self):
        with TemporaryDirectory() as folder:
            run = Path(folder).resolve() / 'new' / 'run'
            with patch('storage_guard.shutil.disk_usage', return_value=Usage(100 * FLOOR, 0, FLOOR)) as usage:
                self.assertEqual(require_free_space(run), FLOOR)
            usage.assert_called_once_with(Path(folder).resolve())
            with patch('storage_guard.shutil.disk_usage', return_value=Usage(100 * FLOOR, 0, FLOOR - 1)):
                with self.assertRaisesRegex(RuntimeError, 'Storage guard'):
                    require_free_space(run)

    def test_unreadable_drive_fails_closed(self):
        with patch('storage_guard.shutil.disk_usage', side_effect=OSError('drive unavailable')):
            with self.assertRaises(OSError):
                require_free_space('.')

    def test_launch_reserve_is_required_above_floor(self):
        with patch('storage_guard.shutil.disk_usage', return_value=Usage(100 * FLOOR, 0, FLOOR + CASE_RESERVE - 1)):
            with self.assertRaisesRegex(RuntimeError, 'reserve'):
                require_free_space('.', CASE_RESERVE)

    def test_low_disk_prevents_case_directory_and_process(self):
        with patch('storage_guard.shutil.disk_usage', return_value=Usage(100 * FLOOR, 0, FLOOR - 1)):
            with patch('batch.Path.mkdir') as mkdir, patch('batch.subprocess.Popen') as launch:
                with self.assertRaisesRegex(RuntimeError, 'Storage guard'):
                    batch.run_case({'id': '001', 'output': 'unused.ipes'})
                mkdir.assert_not_called()
                launch.assert_not_called()

    def test_low_disk_prevents_execute_reading_inputs(self):
        with patch('storage_guard.shutil.disk_usage', return_value=Usage(100 * FLOOR, 0, FLOOR - 1)):
            with patch('batch.read') as read:
                with self.assertRaisesRegex(RuntimeError, 'Storage guard'):
                    batch.execute()
                read.assert_not_called()

    def test_low_disk_during_case_stops_owned_process(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.return_value = -1
        with patch('batch.directory_bytes', return_value=0), patch('batch.time.monotonic', return_value=1):
            with patch('batch.storage', side_effect=RuntimeError('Storage guard: low disk')):
                result = batch.monitor_case(process, 0, 'unused-output', 'unused-temp')
        self.assertEqual(result, (-1, False, False, 'Storage guard: low disk'))
        process.kill.assert_called_once_with()
        process.wait.assert_called_once_with(timeout=5)

    def test_unreadable_output_during_case_stops_owned_process(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.return_value = -1
        with patch('batch.directory_bytes', side_effect=OSError('output unavailable')):
            with patch('batch.time.monotonic', return_value=1):
                result = batch.monitor_case(process, 0, 'unused-output', 'unused-temp')
        self.assertEqual(result, (-1, False, False, 'output unavailable'))
        process.kill.assert_called_once_with()
        process.wait.assert_called_once_with(timeout=5)

    def test_case_cap_includes_temporary_bytes(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.return_value = -1
        with patch('batch.directory_bytes', side_effect=[batch.CASE_LIMIT, 1]):
            with patch('batch.time.monotonic', return_value=1), patch('batch.storage'):
                result = batch.monitor_case(process, 0, 'unused-output', 'unused-temp')
        self.assertEqual(result, (-1, False, True, None))
        process.kill.assert_called_once_with()

    def test_fast_exit_still_checks_final_output_and_temporary_bytes(self):
        process = Mock()
        process.poll.return_value = 0
        process.wait.return_value = 0
        with patch('batch.directory_bytes', side_effect=[batch.CASE_LIMIT, 1]), patch('batch.storage'):
            result = batch.monitor_case(process, 0, 'unused-output', 'unused-temp')
        self.assertEqual(result, (0, False, True, None))
        process.kill.assert_not_called()

    def test_later_mode_cannot_forget_previous_modes_storage(self):
        run_root, temp_root = Path(r'D:\unused-run-root'), Path(r'D:\unused-temp-root')
        with patch.multiple(batch, RUN_ROOT=run_root, OUT=run_root / 'unselected',
                            TEMP_ROOT=temp_root, TEMP=temp_root / 'unselected'):
            with patch('batch.require_free_space', return_value=10 * FLOOR):
                with patch('batch.directory_bytes', side_effect=lambda path: batch.BUDGET if path == run_root else 0):
                    with self.assertRaisesRegex(RuntimeError, 'Storage guard'):
                        batch.storage()


if __name__ == '__main__':
    main()

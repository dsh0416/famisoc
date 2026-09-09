"""Regression checks for cross-platform process handling and corpus streaming."""
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from common import run, exclusive_lock
from import_cpu_vectors import first_cases


class SupportTests(unittest.TestCase):
    def test_failed_child_is_not_reported_as_success(self):
        with tempfile.TemporaryDirectory(prefix="famisoc test ") as directory:
            script = Path(directory) / "child with spaces.py"
            script.write_text("import sys\nprint('child diagnostic')\nsys.exit(7)\n")
            log = Path(directory) / "failure.log"
            with self.assertRaisesRegex(RuntimeError, r"Command failed \(7\)"):
                run([sys.executable, script], log=log)
            self.assertIn("child diagnostic", log.read_text())

    def test_streaming_prefix_handles_quoted_braces_and_escapes(self):
        cases = [{"name": 'brace } { and quote " and slash \\', "nested": {"a": [1, 2]}}, {"name": "second"}]
        stream = io.BytesIO((json.dumps(cases)[:-1] + ', {"incomplete":').encode())
        self.assertEqual(first_cases(stream, 2), cases)
        with self.assertRaisesRegex(ValueError, "Truncated"):
            first_cases(io.BytesIO(b'[{"unfinished":'), 1)

    def test_lock_excludes_other_writers_and_releases(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "build.lock"
            with exclusive_lock(path):
                with self.assertRaises(OSError):
                    with exclusive_lock(path):
                        self.fail("concurrent writer acquired the lock")
            with exclusive_lock(path):
                pass


if __name__ == "__main__":
    unittest.main()

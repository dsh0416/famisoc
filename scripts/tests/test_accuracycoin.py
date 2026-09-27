"""Guard against accepting unrelated or unfinished screen text as a pass."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from accuracycoin import read_results


class AccuracyCoinResultTests(unittest.TestCase):
    def verdict(self, row, name="Open Bus"):
        rows = [" " * 32 for _ in range(30)]
        rows[7] = row.ljust(32)
        return read_results({"tests": [{"name": name}]}, rows)[0]

    def test_fail_preserves_alphanumeric_error(self):
        result = self.verdict(" FAIL A OPEN BUS")
        self.assertEqual((result["status"], result["code"]), ("FAIL", "A"))

    def test_pass_requires_the_matching_test_name(self):
        self.assertEqual(self.verdict(" PASS   OPEN BUS")["status"], "PASS")
        self.assertEqual(self.verdict(" PASS   RAM MIRRORING")["status"], "UNREADABLE")

    def test_pending_skipped_and_corrupt_results_are_not_passes(self):
        for label, expected in [("TEST", "NOT_RUN"), ("....", "RUNNING"),
                                ("SKIP", "SKIP"), ("????", "UNREADABLE")]:
            self.assertEqual(self.verdict(f" {label}   OPEN BUS")["status"], expected)


if __name__ == "__main__":
    unittest.main()

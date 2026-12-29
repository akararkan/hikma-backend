import csv
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import evaluate  # noqa: E402


class EvaluateTests(unittest.TestCase):
    def write(self, rows):
        fd, path = tempfile.mkstemp(suffix=".csv")
        os.close(fd)
        with open(path, "w", newline="") as fh:
            w = csv.writer(fh)
            w.writerow(["asset_id", "surface", "category", "label", "first_score", "sg2_score"])
            w.writerows(rows)
        self.addCleanup(os.remove, path)
        return path

    def test_precision_recall_and_ignored_rows(self):
        path = self.write([("a", "avatar", "SEXUAL", "CONFIRMED", 0.9, 0.95), ("b", "avatar", "SEXUAL", "CONFIRMED", 0.4, 0.7),
                           ("c", "avatar", "SEXUAL", "FALSE_POSITIVE", 0.6, 0.1), ("d", "avatar", "SEXUAL", "FALSE_POSITIVE", 0.1, 0.05),
                           ("e", "avatar", "SEXUAL", "", 0.99, 0.99)])
        rows = evaluate.load(path)
        self.assertEqual(len(rows), 4)
        c = {p["threshold"]: p for p in evaluate.curve(rows, "sg2", 0.5)}
        self.assertEqual(c[0.5]["flagged"], 2)
        self.assertAlmostEqual(c[0.5]["precision"], 1.0)
        self.assertAlmostEqual(c[0.5]["recall"], 1.0)
        self.assertAlmostEqual(c[0.0]["precision"], 0.5)

    def test_agreement_table_says_who_was_right(self):
        path = self.write([("a", "s", "SEXUAL", "CONFIRMED", 0.9, 0.9), ("b", "s", "SEXUAL", "FALSE_POSITIVE", 0.7, 0.1),
                           ("c", "s", "SEXUAL", "CONFIRMED", 0.1, 0.8), ("d", "s", "SEXUAL", "FALSE_POSITIVE", 0.1, 0.1)])
        t = evaluate.agreement(evaluate.load(path), 0.5, 0.6)
        self.assertEqual(t["both_high"], [1, 0])
        self.assertEqual(t["first_only"], [0, 1])   # first model alone was wrong
        self.assertEqual(t["sg2_only"], [1, 0])     # second opinion caught a real one
        self.assertEqual(t["neither"], [0, 1])

    def test_surface_filter_and_cli(self):
        path = self.write([("a", "avatar", "VIOLENCE", "CONFIRMED", "", 0.9), ("b", "story", "VIOLENCE", "FALSE_POSITIVE", "", 0.9)])
        self.assertEqual(len(evaluate.load(path, "avatar")), 1)
        self.assertEqual(evaluate.main([path, "--surface", "avatar", "--step", "0.5"]), 0)


if __name__ == "__main__":
    unittest.main()

import json
import math
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from filmref import compare_core as cc
from filmref import golden as gd
from filmref import patches as pt

TOOLS = Path(__file__).resolve().parents[1]


def synthetic_film(rgb):
    """Stand-in for a reference: a per-channel S-curve, display-ish 0..0.75."""
    return [0.75 * (c / (c + 0.35)) if c > 0 else 0.0005 for c in rgb]


class CompareCoreTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = pt.build_document()
        cls.patches = cls.doc["patches"]
        cls.want = [synthetic_film(r) for r in pt.input_rows(cls.doc)]

    def idx(self, pid):
        return next(i for i, p in enumerate(self.patches) if p["id"] == pid)

    def test_contract_tiers_are_ordered(self):
        exact, table, gpu = (cc.tier_limits(t) for t in ("exact", "table", "gpu"))
        for key in cc.LIMIT_KEYS:
            self.assertEqual(exact[key], 0.0)
            self.assertLessEqual(table[key], gpu[key], key)
        with self.assertRaises(KeyError):
            cc.tier_limits("nope")

    def test_identical_passes_exact(self):
        rep = cc.compare(self.want, [list(r) for r in self.want], self.patches, cc.tier_limits("exact"))
        self.assertTrue(rep["summary"]["pass"])
        self.assertEqual(rep["summary"]["de2000_max"], 0.0)
        self.assertEqual(rep["summary"]["abs_max"], 0.0)

    def test_single_required_shift_is_reported_by_id(self):
        got = [list(r) for r in self.want]
        i = self.idx("skin_light_ev+0.0")
        got[i][0] += 0.01
        rep = cc.compare(self.want, got, self.patches, cc.tier_limits("exact"))
        self.assertFalse(rep["summary"]["pass"])
        self.assertEqual(rep["summary"]["failed_required"], ["skin_light_ev+0.0"])
        self.assertAlmostEqual(rep["rows"][i]["abs_err"][0], 0.01, places=12)
        self.assertGreater(rep["rows"][i]["de2000"], 0.5)

    def test_small_shift_passes_gpu_but_not_exact(self):
        got = [[c * 1.0005 for c in r] for r in self.want]
        self.assertTrue(cc.compare(self.want, got, self.patches, cc.tier_limits("gpu"))["summary"]["pass"])
        self.assertFalse(cc.compare(self.want, got, self.patches, cc.tier_limits("exact"))["summary"]["pass"])

    def test_large_shift_fails_gpu(self):
        got = [[c * 1.2 for c in r] for r in self.want]
        rep = cc.compare(self.want, got, self.patches, cc.tier_limits("gpu"))
        self.assertFalse(rep["summary"]["pass"])
        self.assertGreater(len(rep["summary"]["failed_required"]), 10)

    def test_mean_rule_fails_even_when_every_patch_is_under_max(self):
        got = [[c * 1.01 for c in r] for r in self.want]
        limits = dict(cc.tier_limits("gpu"), de2000_mean=0.01, de2000_max=100.0, de_itp_max=100.0, atol=1, rtol=1)
        rep = cc.compare(self.want, got, self.patches, limits)
        self.assertEqual(rep["summary"]["failed_required"], [])
        self.assertFalse(rep["summary"]["de2000_mean_ok"])
        self.assertFalse(rep["summary"]["pass"])

    def test_nan_on_one_side_fails_required_and_diagnostic(self):
        for pid in ("gray_ev+0.0", "dwg_outside_red"):
            got = [list(r) for r in self.want]
            got[self.idx(pid)][1] = math.nan
            rep = cc.compare(self.want, got, self.patches, cc.tier_limits("gpu"))
            self.assertFalse(rep["summary"]["pass"], pid)
            failed = rep["summary"]["failed_required"] + rep["summary"]["failed_diagnostic"]
            self.assertEqual(failed, [pid])

    def test_diagnostic_patch_large_error_does_not_fail(self):
        got = [list(r) for r in self.want]
        got[self.idx("locus_520nm")] = [0.5, 0.0, 0.5]
        rep = cc.compare(self.want, got, self.patches, cc.tier_limits("gpu"))
        self.assertTrue(rep["summary"]["pass"])

    def test_row_count_mismatch_raises(self):
        with self.assertRaises(ValueError):
            cc.compare(self.want[:-1], self.want, self.patches, cc.tier_limits("gpu"))

    def test_report_text_names_failing_patch(self):
        got = [list(r) for r in self.want]
        got[self.idx("foliage_ev+0.0")][2] += 0.05
        text = cc.format_report(cc.compare(self.want, got, self.patches, cc.tier_limits("gpu")), label="X")
        self.assertIn("X: FAIL", text)
        self.assertIn("foliage_ev+0.0", text)


class CompareCliTest(unittest.TestCase):
    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(TOOLS / "compare.py"), *map(str, args)],
                              capture_output=True, text=True)

    def test_cli_exit_codes_and_json(self):
        doc = pt.build_document()
        want = [synthetic_film(r) for r in pt.input_rows(doc)]
        with tempfile.TemporaryDirectory() as t:
            t = Path(t)
            gd.write_rows(t / "want" / "FR-A" / gd.OUTPUT_NAME, want)
            gd.write_rows(t / "same" / "FR-A" / gd.OUTPUT_NAME, want)
            bad = [[c + 0.02 for c in r] for r in want]
            gd.write_rows(t / "bad.f32", bad)
            ok = self.run_cli("--roots", t / "want", t / "same", "--tier", "exact", "--json", t / "r.json")
            self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
            self.assertIn("FR-A [exact]: PASS", ok.stdout)
            self.assertTrue(json.loads((t / "r.json").read_text())["FR-A"]["summary"]["pass"])
            fail = self.run_cli(t / "want" / "FR-A", t / "bad.f32", "--tier", "gpu")
            self.assertEqual(fail.returncode, 1)
            self.assertIn("FAIL", fail.stdout)
            loose = self.run_cli(t / "want" / "FR-A", t / "bad.f32", "--tier", "gpu", "--atol", "0.03",
                                 "--de2000-max", "50", "--de2000-mean", "50", "--de-itp-max", "500")
            self.assertEqual(loose.returncode, 0, loose.stdout)
            missing = self.run_cli("--roots", t / "nothing", t / "same")
            self.assertEqual(missing.returncode, 2)


if __name__ == "__main__":
    unittest.main()

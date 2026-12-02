import json
import math
import unittest
from collections import Counter

from filmref import patches as pt


class PatchSetTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = pt.build_document()
        cls.by_id = {p["id"]: p for p in cls.doc["patches"]}

    def test_committed_json_matches_builder(self):
        on_disk = pt.default_path().read_text()
        self.assertEqual(on_disk, pt.dumps(self.doc),
                         "patches.json is stale: run `python3 tools/film-ref/filmref/patches.py`")

    def test_group_counts(self):
        counts = Counter(p["group"] for p in self.doc["patches"])
        self.assertEqual(counts["gray_ladder"], 33)
        self.assertEqual(counts["neutral_gradient"], 17)
        self.assertEqual(counts["primaries"], 12)
        self.assertEqual(counts["dwg_edge"], 6)
        self.assertEqual(counts["spectral_locus"], 5)
        self.assertEqual(counts["memory"], 27)
        self.assertEqual(counts["hdr_saturated"], 5)
        self.assertEqual(self.doc["count"], 105)

    def test_unique_ids(self):
        ids = [p["id"] for p in self.doc["patches"]]
        self.assertEqual(len(ids), len(set(ids)))

    def test_gray_ladder_is_minus8_to_plus8_in_half_stops(self):
        ladder = [p for p in self.doc["patches"] if p["group"] == "gray_ladder"]
        evs = [p["source"]["ev"] for p in ladder]
        self.assertEqual(evs, [i / 2 for i in range(-16, 17)])
        for p in ladder:
            want = 0.18 * 2 ** p["source"]["ev"]
            r, g, b = p["dwg_linear"]
            self.assertTrue(r == g == b)
            self.assertAlmostEqual(r, want, delta=1e-9)
            self.assertEqual(p["range"], "hdr" if want > 1.0 else "sdr")
        self.assertEqual(self.by_id["gray_ev+0.0"]["dwg_linear"], [0.18, 0.18, 0.18])
        # SDR/HDR split lands between +2.0 EV (0.72) and +2.5 EV (1.018).
        self.assertEqual(self.by_id["gray_ev+2.0"]["range"], "sdr")
        self.assertEqual(self.by_id["gray_ev+2.5"]["range"], "hdr")

    def test_neutral_gradient_endpoints(self):
        self.assertEqual(self.by_id["neutral_00of16"]["dwg_linear"], [0.0, 0.0, 0.0])
        self.assertEqual(self.by_id["neutral_16of16"]["dwg_linear"], [1.0, 1.0, 1.0])

    def test_required_iff_in_dwg_gamut(self):
        for p in self.doc["patches"]:
            self.assertEqual(p["in_dwg_gamut"], min(p["dwg_linear"]) >= 0, p["id"])
            if not p["in_dwg_gamut"]:
                self.assertFalse(p["required"], p["id"])
        diagnostic = sorted(p["id"] for p in self.doc["patches"] if not p["required"])
        self.assertEqual(diagnostic, sorted(["dwg_outside_red", "dwg_outside_green", "dwg_outside_blue",
                                             "locus_500nm", "locus_520nm"]))

    def test_edge_patches_bracket_the_dwg_primaries(self):
        near, out = self.by_id["dwg_near_red"]["dwg_linear"], self.by_id["dwg_outside_red"]["dwg_linear"]
        self.assertEqual(near, [0.25, 0.025, 0.025])
        self.assertEqual(out, [0.25, -0.025, -0.025])

    def test_memory_colours_scale_by_ev(self):
        for name in ("skin_light", "sky_blue", "foliage"):
            base = self.by_id[f"{name}_ev+0.0"]["dwg_linear"]
            up = self.by_id[f"{name}_ev+2.0"]["dwg_linear"]
            for b, u in zip(base, up):
                self.assertAlmostEqual(u, 4 * b, delta=1e-8)

    def test_hdr_group_exceeds_one(self):
        for p in self.doc["patches"]:
            if p["group"] == "hdr_saturated":
                self.assertEqual(p["range"], "hdr", p["id"])

    def test_all_values_finite_and_json_roundtrip(self):
        for p in self.doc["patches"]:
            self.assertTrue(all(math.isfinite(c) for c in p["dwg_linear"]))
        self.assertEqual(json.loads(pt.dumps(self.doc)), self.doc)


if __name__ == "__main__":
    unittest.main()

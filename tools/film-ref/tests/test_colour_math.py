import math
import unittest

from filmref import colour_math as cm

# DWG -> XYZ as published for DaVinci Wide Gamut (D65).
DWG_TO_XYZ_PUBLISHED = (
    (0.70062239, 0.14877482, 0.10105872),
    (0.27411851, 0.87363190, -0.14775041),
    (-0.09896291, -0.13789533, 1.32591599),
)

# CIEDE2000 test data (Sharma, Wu, Dalal 2005).
SHARMA = [
    ((50.0, 2.6772, -79.7751), (50.0, 0.0, -82.7485), 2.0425),
    ((50.0, 3.1571, -77.2803), (50.0, 0.0, -82.7485), 2.8615),
    ((50.0, 2.8361, -74.0200), (50.0, 0.0, -82.7485), 3.4412),
    ((50.0, 0.0, 0.0), (50.0, -1.0, 2.0), 2.3669),
    ((50.0, 2.5, 0.0), (73.0, 25.0, -18.0), 27.1492),
    ((50.0, 2.5, 0.0), (61.0, -5.0, 29.0), 22.8977),
    ((60.2574, -34.0099, 36.2677), (60.4626, -34.1751, 39.4387), 1.2644),
    ((63.0109, -31.0961, -5.8663), (62.8187, -29.7946, -4.0864), 1.2630),
]


class ColourMathTest(unittest.TestCase):
    def test_dwg_matrix_matches_published(self):
        for got_row, want_row in zip(cm.DWG_TO_XYZ, DWG_TO_XYZ_PUBLISHED):
            for g, w in zip(got_row, want_row):
                self.assertAlmostEqual(g, w, places=7)

    def test_white_maps_to_d65_and_back(self):
        xyz = cm.mat_vec(cm.DWG_TO_XYZ, (1.0, 1.0, 1.0))
        d65 = cm.xy_to_xyz(cm.D65_XY)
        for a, b in zip(xyz, d65):
            self.assertAlmostEqual(a, b, places=12)
        back = cm.mat_vec(cm.XYZ_TO_DWG, xyz)
        for c in back:
            self.assertAlmostEqual(c, 1.0, places=12)

    def test_rec709_to_dwg_preserves_white(self):
        m = cm.rgb_to_rgb_matrix("rec709", "dwg")
        for c in cm.mat_vec(m, (0.5, 0.5, 0.5)):
            self.assertAlmostEqual(c, 0.5, places=12)

    def test_ciede2000_sharma_vectors(self):
        for lab1, lab2, want in SHARMA:
            self.assertAlmostEqual(cm.delta_e2000(lab1, lab2), want, places=4, msg=(lab1, lab2))
            self.assertAlmostEqual(cm.delta_e2000(lab2, lab1), want, places=4, msg="symmetry")

    def test_identical_colours_have_zero_difference(self):
        rgb = (0.3, 0.2, 0.1)
        self.assertEqual(cm.delta_e2000(cm.dwg_to_lab(rgb), cm.dwg_to_lab(rgb)), 0.0)
        self.assertEqual(cm.delta_e_itp(cm.dwg_to_ictcp(rgb), cm.dwg_to_ictcp(rgb)), 0.0)

    def test_lab_of_white_and_grey(self):
        l, a, b = cm.dwg_to_lab((1.0, 1.0, 1.0))
        self.assertAlmostEqual(l, 100.0, places=9)
        self.assertAlmostEqual(a, 0.0, places=9)
        self.assertAlmostEqual(b, 0.0, places=9)
        self.assertAlmostEqual(cm.dwg_to_lab((0.18, 0.18, 0.18))[0], 49.4961, places=3)

    def test_ictcp_matches_independent_library(self):
        # Values computed with an independent colour library (BT.2100, absolute cd/m2 input).
        cases = [
            ((1.0, 1.0, 1.0), (0.508078421517399, 0.0, 0.0)),
            ((0.3, 0.2, 0.1), (0.37280943, -0.1201206, 0.06220872)),
            ((0.01, 0.5, 2.0), (0.34975812, 0.19749989, -0.40007949)),
        ]
        for rgb, want in cases:
            got = cm.dwg_to_ictcp(rgb)
            for g, w in zip(got, want):
                self.assertAlmostEqual(g, w, places=7, msg=rgb)

    def test_itp_scale(self):
        # 720 * |dI| for a pure intensity step.
        a, b = (0.5, 0.0, 0.0), (0.51, 0.0, 0.0)
        self.assertAlmostEqual(cm.delta_e_itp(a, b), 7.2, places=9)

    def test_srgb8_decode(self):
        self.assertEqual(cm.srgb8_to_linear(0), 0.0)
        self.assertAlmostEqual(cm.srgb8_to_linear(255), 1.0, places=12)
        self.assertAlmostEqual(cm.srgb8_to_linear(118), 0.181164, places=5)

    def test_negative_components_stay_finite(self):
        rgb = (-0.05, 0.2, 0.3)
        self.assertTrue(all(map(math.isfinite, cm.dwg_to_lab(rgb))))
        self.assertTrue(all(map(math.isfinite, cm.dwg_to_ictcp(rgb))))


if __name__ == "__main__":
    unittest.main()

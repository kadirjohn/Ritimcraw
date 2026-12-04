"""Shaper coding, LUT layout, float16 coding and interpolation error bounds (WP 6.2)."""

import math
import unittest

from filmref import lut3d
from filmref import shaper as sh


class ShaperTest(unittest.TestCase):
    def test_round_trip_over_the_documented_range(self):
        for i in range(-160, 161):  # -8 .. +8 EV in 0.05 EV steps
            x = 0.18 * 2.0 ** (i / 20)
            self.assertAlmostEqual(sh.di_decode(sh.di_encode(x)) / x, 1.0, places=12)
        for i in range(0, 1001):
            c = i / 1000
            self.assertAlmostEqual(sh.di_encode(sh.di_decode(c)), c, places=12)

    def test_black_is_a_grid_node_and_the_curve_is_continuous(self):
        self.assertEqual(sh.di_encode(0.0), 0.0)
        self.assertEqual(sh.di_decode(0.0), 0.0)
        cut = 0.00262409
        self.assertAlmostEqual(sh.di_encode(cut), sh.di_encode(cut * (1 + 1e-9)), places=6)
        self.assertAlmostEqual(sh.di_decode(0.02740668), sh.di_decode(0.02740668 + 1e-12), places=8)

    def test_documented_range_numbers(self):
        # docs/FILM_PACK_FORMAT.md: -8 EV -> ~0.0073 (linear toe), +8 EV -> ~0.918, code 1 -> ~100 linear
        self.assertAlmostEqual(sh.ev_to_code(sh.DI, -8), 0.0073, places=3)
        self.assertAlmostEqual(sh.ev_to_code(sh.DI, 8), 0.918, places=3)
        self.assertAlmostEqual(sh.di_decode(1.0), 100.0, delta=0.5)
        self.assertAlmostEqual(sh.ev_to_code(sh.DI, 0), 0.336, places=3)

    def test_monotonic(self):
        prev = -1.0
        for i in range(2001):
            c = sh.di_encode(i / 20)
            self.assertGreater(c, prev)
            prev = c

    def test_unknown_kind(self):
        with self.assertRaises(ValueError):
            sh.encode("log_c", 0.18)
        with self.assertRaises(ValueError):
            sh.describe("log_c")


def affine(code):
    r, g, b = code
    return [0.1 + 0.5 * r - 0.2 * g + 0.3 * b, 0.7 * g + 0.05 * r, -0.25 + b + 0.125 * r * 0 + 0.4 * g]


class LutTest(unittest.TestCase):
    def table_from_code_fn(self, n, fn):
        return [fn(c) for c in lut3d.grid_codes(n)]

    def test_layout_red_fastest(self):
        n = 4
        codes = lut3d.grid_codes(n)
        self.assertEqual(len(codes), 64)
        self.assertEqual(codes[lut3d.index(n, 1, 0, 0)], (1 / 3, 0.0, 0.0))
        self.assertEqual(codes[lut3d.index(n, 0, 1, 0)], (0.0, 1 / 3, 0.0))
        self.assertEqual(codes[lut3d.index(n, 0, 0, 1)], (0.0, 0.0, 1 / 3))
        self.assertEqual(lut3d.index(n, 3, 3, 3), 63)

    def test_grid_inputs_are_shaper_decoded(self):
        inputs = lut3d.grid_inputs(3)
        self.assertEqual(inputs[0], (0.0, 0.0, 0.0))
        self.assertAlmostEqual(inputs[1][0], sh.di_decode(0.5))
        self.assertAlmostEqual(inputs[-1][2], sh.di_decode(1.0))

    def test_both_interpolations_reproduce_affine_functions(self):
        n = 5
        table = self.table_from_code_fn(n, affine)
        for sample in (lut3d.sample_trilinear, lut3d.sample_tetrahedral):
            for code in ((0.1, 0.2, 0.3), (0.9, 0.05, 0.6), (0.5, 0.5, 0.5), (0.33, 0.77, 0.01), (1.0, 0.0, 1.0)):
                got = sample(table, n, code)
                want = affine(code)
                for g, w in zip(got, want):
                    self.assertAlmostEqual(g, w, places=12, msg=f"{sample.__name__} {code}")

    def test_nodes_are_exact(self):
        n = 5
        fn = lambda c: [math.sin(3 * c[0]) + c[1] ** 2, math.exp(-c[2]), c[0] * c[1] * c[2]]  # noqa: E731
        table = self.table_from_code_fn(n, fn)
        for (r, g, b) in ((0, 0, 0), (4, 4, 4), (1, 3, 2), (4, 0, 2)):
            code = (r / 4, g / 4, b / 4)
            for sample in (lut3d.sample_trilinear, lut3d.sample_tetrahedral):
                for x, y in zip(sample(table, n, code), table[lut3d.index(n, r, g, b)]):
                    self.assertAlmostEqual(x, y, places=12)

    def test_smooth_function_error_bound(self):
        # second-order error: |err| <= h^2/8 * max|f''| per axis sum; f = sin(2c)*..., h = 1/16
        n = 17
        fn = lambda c: [math.sin(2 * c[0]) + math.cos(2 * c[1]), math.sin(2 * c[2]), math.sin(c[0] + c[1] + c[2])]  # noqa: E731
        table = self.table_from_code_fn(n, fn)
        h = 1 / (n - 1)
        bound = 3 * (h * h / 8) * 4 * 1.01
        import random
        rng = random.Random(1)
        for _ in range(500):
            code = (rng.random(), rng.random(), rng.random())
            want = fn(code)
            for sample in (lut3d.sample_trilinear, lut3d.sample_tetrahedral):
                err = max(abs(a - b) for a, b in zip(sample(table, n, code), want))
                self.assertLess(err, bound, f"{sample.__name__} {code}")

    def test_tetrahedral_is_exact_on_the_neutral_axis(self):
        # The reason tetrahedral was chosen: the grey axis interpolates only
        # between diagonal nodes, never through coloured corners.
        n = 5
        fn = lambda c: [c[0] ** 3 + 5 * c[1] * (1 - c[2]), c[1], c[2]]  # noqa: E731
        table = self.table_from_code_fn(n, fn)
        t = 0.3
        i = int(t * (n - 1))
        f = t * (n - 1) - i
        a, b = table[lut3d.index(n, i, i, i)], table[lut3d.index(n, i + 1, i + 1, i + 1)]
        want = [(1 - f) * x + f * y for x, y in zip(a, b)]
        for x, y in zip(lut3d.sample_tetrahedral(table, n, (t, t, t)), want):
            self.assertAlmostEqual(x, y, places=12)

    def test_out_of_domain_clamps_to_edge(self):
        n = 3
        table = self.table_from_code_fn(n, affine)
        for sample in (lut3d.sample_trilinear, lut3d.sample_tetrahedral):
            self.assertEqual(sample(table, n, (-0.5, -1.0, float("nan"))), affine((0, 0, 0)))
            hi = sample(table, n, (2.0, 7.0, 1.5))
            for x, y in zip(hi, affine((1, 1, 1))):
                self.assertAlmostEqual(x, y, places=12)

    def test_half_round_trip_and_limits(self):
        rows = [[0.0, 1.0, -2.0], [65504.0, 2.0 ** -24, -0.0], [0.333251953125, 0.5, 1e-3]]
        back = lut3d.from_half_bytes(lut3d.to_half_bytes(rows))
        self.assertEqual(back[0], [0.0, 1.0, -2.0])
        self.assertEqual(back[1][0], 65504.0)
        self.assertEqual(back[1][1], 2.0 ** -24)
        self.assertEqual(math.copysign(1, back[1][2]), -1)
        self.assertAlmostEqual(back[2][2], 1e-3, delta=1e-3 * 2 ** -11)
        for bad in (float("nan"), float("inf"), 70000.0):
            with self.assertRaises(ValueError):
                lut3d.to_half_bytes([[bad, 0, 0]])
        with self.assertRaises(ValueError):
            lut3d.from_half_bytes(b"\x00" * 5)

    def test_value_encoding_round_trip(self):
        for y in (1.0, 0.5, 0.171, 3e-5, 0.74):
            self.assertAlmostEqual(lut3d.decode_value("log2", lut3d.encode_value("log2", y)), y, places=12)
        self.assertEqual(lut3d.encode_value("log2", 0.0), lut3d.LOG2_FLOOR)
        self.assertEqual(lut3d.encode_value("linear", 0.25), 0.25)
        with self.assertRaises(ValueError):
            lut3d.encode_value("gamma", 0.5)

    def test_apply_end_to_end_on_a_synthetic_film(self):
        # A smooth synthetic "film" (DWG linear -> display) baked at 33^3 with
        # log2 values reproduces itself on a grey ladder within float16 + interpolation error.
        def film(x):  # S-curve in log exposure over a base+fog floor, like a print
            return [2.8e-4 + 0.72 / (1.0 + math.exp(-1.2 * (math.log2(max(v, 1e-12) / 0.18) + 1.0))) for v in x]
        n = 33
        table = lut3d.quantize_half([[lut3d.encode_value("log2", v) for v in film(x)] for x in lut3d.grid_inputs(n)])
        rows = [[0.18 * 2.0 ** ev] * 3 for ev in range(-8, 9)]
        got = lut3d.apply(table, n, rows, interpolation="tetrahedral", value_encoding="log2")
        for x, g in zip(rows, got):
            w = film(x)
            for a, b in zip(g, w):
                self.assertLess(abs(a - b), 0.002 + 0.01 * b, f"{x[0]}: {a} vs {b}")
        with self.assertRaises(ValueError):
            lut3d.apply(table, n, rows, interpolation="cubic")


if __name__ == "__main__":
    unittest.main()

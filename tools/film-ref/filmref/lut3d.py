"""3D LUT layout, float16 coding and CPU interpolation (WP 6.2).  Stdlib only.

Layout (pack format v1, docs/FILM_PACK_FORMAT.md): N^3 entries, RGB, red
index fastest — entry (r, g, b) lives at ``((b * N) + g) * N + r`` (the
.cube order). Node i of an axis sits at code ``i / (N - 1)`` of the shaper.

Interpolation: ``trilinear`` is the canonical lookup (what a GPU 3D texture
with LINEAR filtering computes; 6.3 uses it). ``tetrahedral`` is provided for
measurement only. Codes outside [0, 1] clamp to the edge.
"""

from __future__ import annotations

import math
import struct
from typing import Callable, Sequence

from . import shaper as sh

INTERPOLATIONS = ("trilinear", "tetrahedral")


def index(n: int, r: int, g: int, b: int) -> int:
    return (b * n + g) * n + r


def grid_codes(n: int) -> list[tuple[float, float, float]]:
    """Node codes in table order (red fastest)."""
    if n < 2:
        raise ValueError("LUT size must be >= 2")
    step = 1.0 / (n - 1)
    return [(r * step, g * step, b * step) for b in range(n) for g in range(n) for r in range(n)]


def grid_inputs(n: int, kind: str = sh.DI) -> list[tuple[float, float, float]]:
    """Node inputs as DWG scene-linear (what the reference is sampled at)."""
    return [tuple(sh.decode(kind, c) for c in node) for node in grid_codes(n)]  # type: ignore[misc]


def build(n: int, fn: Callable[[Sequence[float]], Sequence[float]], kind: str = sh.DI) -> list[list[float]]:
    """Sample fn (DWG linear -> RGB) on the shaped grid; rows in table order."""
    return [list(fn(x)) for x in grid_inputs(n, kind)]


# ---- float16 -------------------------------------------------------------

def to_half_bytes(rows) -> bytes:
    flat = [float(c) for row in rows for c in row]
    for v in flat:
        if not math.isfinite(v) or abs(v) > 65504.0:
            raise ValueError(f"value {v!r} not representable as a finite float16")
    return struct.pack(f"<{len(flat)}e", *flat)


def from_half_bytes(data: bytes, channels: int = 3) -> list[list[float]]:
    if len(data) % (2 * channels):
        raise ValueError(f"half table length {len(data)} not a multiple of {2 * channels}")
    flat = struct.unpack(f"<{len(data) // 2}e", data)
    return [list(flat[i:i + channels]) for i in range(0, len(flat), channels)]


def quantize_half(rows) -> list[list[float]]:
    return from_half_bytes(to_half_bytes(rows), len(rows[0]) if rows else 3)


# ---- interpolation -------------------------------------------------------

def _axis(c: float, n: int) -> tuple[int, float]:
    if not c > 0.0:  # also NaN -> 0
        return 0, 0.0
    if c >= 1.0:
        return n - 2, 1.0
    p = c * (n - 1)
    i = min(int(p), n - 2)
    return i, p - i


def sample_trilinear(table, n: int, code: Sequence[float]) -> list[float]:
    (ri, rf), (gi, gf), (bi, bf) = (_axis(code[0], n), _axis(code[1], n), _axis(code[2], n))
    out = [0.0, 0.0, 0.0]
    for db, wb in ((0, 1.0 - bf), (1, bf)):
        for dg, wg in ((0, 1.0 - gf), (1, gf)):
            for dr, wr in ((0, 1.0 - rf), (1, rf)):
                w = wr * wg * wb
                if w == 0.0:
                    continue
                v = table[index(n, ri + dr, gi + dg, bi + db)]
                out[0] += w * v[0]
                out[1] += w * v[1]
                out[2] += w * v[2]
    return out


def sample_tetrahedral(table, n: int, code: Sequence[float]) -> list[float]:
    (ri, fr), (gi, fg), (bi, fb) = (_axis(code[0], n), _axis(code[1], n), _axis(code[2], n))

    def at(dr, dg, db):
        return table[index(n, ri + dr, gi + dg, bi + db)]

    c000, c111 = at(0, 0, 0), at(1, 1, 1)
    if fr >= fg >= fb:
        a, b_ = at(1, 0, 0), at(1, 1, 0)
        w = (1 - fr, fr - fg, fg - fb, fb)
    elif fr >= fb >= fg:
        a, b_ = at(1, 0, 0), at(1, 0, 1)
        w = (1 - fr, fr - fb, fb - fg, fg)
    elif fb >= fr >= fg:
        a, b_ = at(0, 0, 1), at(1, 0, 1)
        w = (1 - fb, fb - fr, fr - fg, fg)
    elif fg >= fr >= fb:
        a, b_ = at(0, 1, 0), at(1, 1, 0)
        w = (1 - fg, fg - fr, fr - fb, fb)
    elif fg >= fb >= fr:
        a, b_ = at(0, 1, 0), at(0, 1, 1)
        w = (1 - fg, fg - fb, fb - fr, fr)
    else:  # fb >= fg >= fr
        a, b_ = at(0, 0, 1), at(0, 1, 1)
        w = (1 - fb, fb - fg, fg - fr, fr)
    return [w[0] * c000[k] + w[1] * a[k] + w[2] * b_[k] + w[3] * c111[k] for k in range(3)]


def apply(table, n: int, rows_linear, kind: str = sh.DI, interpolation: str = "tetrahedral",
          value_encoding: str = "linear") -> list[list[float]]:
    """Evaluate the table on DWG scene-linear rows.

    shaper -> interpolate the STORED (encoded) values -> decode -> float32.
    Arithmetic is float64 on the (already float16) table values; the result
    is rounded to float32 like the GPU stage's output.
    """
    if interpolation == "trilinear":
        sample = sample_trilinear
    elif interpolation == "tetrahedral":
        sample = sample_tetrahedral
    else:
        raise ValueError(f"unknown interpolation {interpolation!r}")
    out = []
    for x in rows_linear:
        code = [sh.encode(kind, float(c)) for c in x]
        out.append([_f32(decode_value(value_encoding, v)) for v in sample(table, n, code)])
    return out


# ---- stored value encoding ----------------------------------------------
#
# 'linear': the table holds DWG linear output.
# 'log2'  : the table holds log2(max(y, 2^LOG2_FLOOR)); decode = 2^v. The
#           film output is a print/scan value in [0, 1]; interpolating its
#           log keeps the exponential density->transmittance shape (and the
#           neutral axis) far straighter than linear values do (measured,
#           docs/FILM_PACK_FORMAT.md).

VALUE_ENCODINGS = ("linear", "log2")
LOG2_FLOOR = -20.0


def encode_value(enc: str, y: float) -> float:
    if enc == "linear":
        return y
    if enc == "log2":
        return max(math.log2(y), LOG2_FLOOR) if y > 0.0 else LOG2_FLOOR
    raise ValueError(f"unknown value encoding {enc!r}")


def decode_value(enc: str, v: float) -> float:
    if enc == "linear":
        return v
    if enc == "log2":
        return 2.0 ** v
    raise ValueError(f"unknown value encoding {enc!r}")


def _f32(v: float) -> float:
    return struct.unpack("<f", struct.pack("<f", v))[0]

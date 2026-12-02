"""Colour math for the film reference toolchain (stdlib only, float64).

Working space (plan D2): DaVinci Wide Gamut, scene-linear, D65 white.
Everything here is public colour-science math (primaries -> matrix, CIE Lab,
CIEDE2000, BT.2100 ICtCp / BT.2124 dE_ITP); no film data.
"""

from __future__ import annotations

import math
from typing import Sequence

Vec3 = tuple[float, float, float]
Mat3 = tuple[Vec3, Vec3, Vec3]

D65_XY = (0.3127, 0.3290)

# Chromaticities (x, y) of R, G, B.
PRIMARIES = {
    # Blackmagic DaVinci Wide Gamut (DaVinci Resolve 17 Wide Gamut Intermediate whitepaper).
    "dwg": ((0.8000, 0.3130), (0.1682, 0.9877), (0.0790, -0.1155)),
    "rec709": ((0.640, 0.330), (0.300, 0.600), (0.150, 0.060)),
    "rec2020": ((0.708, 0.292), (0.170, 0.797), (0.131, 0.046)),
}


def xy_to_xyz(xy: Sequence[float], big_y: float = 1.0) -> Vec3:
    x, y = xy
    return (x * big_y / y, big_y, (1.0 - x - y) * big_y / y)


def mat_mul(a: Mat3, b: Mat3) -> Mat3:
    return tuple(
        tuple(sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3)) for i in range(3)
    )  # type: ignore[return-value]


def mat_vec(m: Mat3, v: Sequence[float]) -> Vec3:
    return (
        m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
        m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
        m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2],
    )


def mat_inv(m: Mat3) -> Mat3:
    (a, b, c), (d, e, f), (g, h, i) = m
    det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    if abs(det) < 1e-300:
        raise ValueError("singular matrix")
    inv = (
        ((e * i - f * h), -(b * i - c * h), (b * f - c * e)),
        (-(d * i - f * g), (a * i - c * g), -(a * f - c * d)),
        ((d * h - e * g), -(a * h - b * g), (a * e - b * d)),
    )
    return tuple(tuple(v / det for v in row) for row in inv)  # type: ignore[return-value]


def rgb_to_xyz_matrix(primaries: str, white_xy: Sequence[float] = D65_XY) -> Mat3:
    """RGB->XYZ (white Y = 1) from chromaticities, the SMPTE RP 177 way."""
    prim = PRIMARIES[primaries]
    cols = [xy_to_xyz(p) for p in prim]
    p = tuple(tuple(cols[j][i] for j in range(3)) for i in range(3))
    s = mat_vec(mat_inv(p), xy_to_xyz(white_xy))  # type: ignore[arg-type]
    return tuple(tuple(p[i][j] * s[j] for j in range(3)) for i in range(3))  # type: ignore[return-value]


def rgb_to_rgb_matrix(src: str, dst: str) -> Mat3:
    """Same-white (D65) primaries conversion; no chromatic adaptation needed."""
    return mat_mul(mat_inv(rgb_to_xyz_matrix(dst)), rgb_to_xyz_matrix(src))


DWG_TO_XYZ = rgb_to_xyz_matrix("dwg")
XYZ_TO_DWG = mat_inv(DWG_TO_XYZ)


def xyy_to_dwg(xy: Sequence[float], big_y: float) -> Vec3:
    return mat_vec(XYZ_TO_DWG, xy_to_xyz(xy, big_y))


def srgb8_to_linear(code: int) -> float:
    v = code / 255.0
    return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4


# ---------------------------------------------------------------- CIE Lab

_D65_XYZ = xy_to_xyz(D65_XY)


def xyz_to_lab(xyz: Sequence[float], white: Sequence[float] = _D65_XYZ) -> Vec3:
    def f(t: float) -> float:
        d = 6.0 / 29.0
        if t > d ** 3:
            return math.copysign(abs(t) ** (1.0 / 3.0), t)
        return t / (3 * d * d) + 4.0 / 29.0

    fx, fy, fz = (f(xyz[i] / white[i]) for i in range(3))
    return (116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))


def dwg_to_lab(rgb: Sequence[float]) -> Vec3:
    return xyz_to_lab(mat_vec(DWG_TO_XYZ, rgb))


def delta_e2000(lab1: Sequence[float], lab2: Sequence[float]) -> float:
    """CIEDE2000 (Sharma, Wu, Dalal 2005), kL = kC = kH = 1."""
    l1, a1, b1 = lab1
    l2, a2, b2 = lab2
    c1 = math.hypot(a1, b1)
    c2 = math.hypot(a2, b2)
    cbar = (c1 + c2) / 2.0
    g = 0.5 * (1.0 - math.sqrt(cbar ** 7 / (cbar ** 7 + 25.0 ** 7))) if cbar > 0 else 0.0
    a1p, a2p = (1.0 + g) * a1, (1.0 + g) * a2
    c1p, c2p = math.hypot(a1p, b1), math.hypot(a2p, b2)

    def hue(b: float, ap: float) -> float:
        if b == 0 and ap == 0:
            return 0.0
        h = math.degrees(math.atan2(b, ap))
        return h + 360.0 if h < 0 else h

    h1p, h2p = hue(b1, a1p), hue(b2, a2p)
    dlp = l2 - l1
    dcp = c2p - c1p
    if c1p * c2p == 0:
        dhp = 0.0
    else:
        dhp = h2p - h1p
        if dhp > 180.0:
            dhp -= 360.0
        elif dhp < -180.0:
            dhp += 360.0
    dhp_big = 2.0 * math.sqrt(c1p * c2p) * math.sin(math.radians(dhp / 2.0))

    lbp = (l1 + l2) / 2.0
    cbp = (c1p + c2p) / 2.0
    if c1p * c2p == 0:
        hbp = h1p + h2p
    elif abs(h1p - h2p) <= 180.0:
        hbp = (h1p + h2p) / 2.0
    elif h1p + h2p < 360.0:
        hbp = (h1p + h2p + 360.0) / 2.0
    else:
        hbp = (h1p + h2p - 360.0) / 2.0

    t = (
        1.0
        - 0.17 * math.cos(math.radians(hbp - 30.0))
        + 0.24 * math.cos(math.radians(2.0 * hbp))
        + 0.32 * math.cos(math.radians(3.0 * hbp + 6.0))
        - 0.20 * math.cos(math.radians(4.0 * hbp - 63.0))
    )
    d_theta = 30.0 * math.exp(-(((hbp - 275.0) / 25.0) ** 2))
    rc = 2.0 * math.sqrt(cbp ** 7 / (cbp ** 7 + 25.0 ** 7)) if cbp > 0 else 0.0
    sl = 1.0 + (0.015 * (lbp - 50.0) ** 2) / math.sqrt(20.0 + (lbp - 50.0) ** 2)
    sc = 1.0 + 0.045 * cbp
    sh = 1.0 + 0.015 * cbp * t
    rt = -math.sin(math.radians(2.0 * d_theta)) * rc
    return math.sqrt(
        (dlp / sl) ** 2
        + (dcp / sc) ** 2
        + (dhp_big / sh) ** 2
        + rt * (dcp / sc) * (dhp_big / sh)
    )


# ------------------------------------------------------- ICtCp / dE_ITP

_PQ_M1 = 2610.0 / 16384.0
_PQ_M2 = 2523.0 / 4096.0 * 128.0
_PQ_C1 = 3424.0 / 4096.0
_PQ_C2 = 2413.0 / 4096.0 * 32.0
_PQ_C3 = 2392.0 / 4096.0 * 32.0

# BT.2100: BT.2020 RGB -> LMS (integer/4096 form) and L'M'S' -> ICtCp.
_RGB2020_TO_LMS: Mat3 = (
    (1688.0 / 4096.0, 2146.0 / 4096.0, 262.0 / 4096.0),
    (683.0 / 4096.0, 2951.0 / 4096.0, 462.0 / 4096.0),
    (99.0 / 4096.0, 309.0 / 4096.0, 3688.0 / 4096.0),
)
_LMSP_TO_ICTCP: Mat3 = (
    (0.5, 0.5, 0.0),
    (6610.0 / 4096.0, -13613.0 / 4096.0, 7003.0 / 4096.0),
    (17933.0 / 4096.0, -17390.0 / 4096.0, -543.0 / 4096.0),
)
_DWG_TO_2020 = rgb_to_rgb_matrix("dwg", "rec2020")

# Scene-linear 1.0 is placed at this absolute luminance for ICtCp
# (BT.2408-style SDR reference-white anchor; documented in the contract).
ITP_NITS_PER_UNIT = 100.0


def _pq_encode(v: float) -> float:
    # Sign-preserving so out-of-gamut (negative) samples stay comparable.
    y = abs(v) / 10000.0
    yp = y ** _PQ_M1
    e = ((_PQ_C1 + _PQ_C2 * yp) / (1.0 + _PQ_C3 * yp)) ** _PQ_M2
    return math.copysign(e, v)


def dwg_to_ictcp(rgb: Sequence[float], nits_per_unit: float = ITP_NITS_PER_UNIT) -> Vec3:
    rgb2020 = mat_vec(_DWG_TO_2020, rgb)
    lms = mat_vec(_RGB2020_TO_LMS, [c * nits_per_unit for c in rgb2020])
    return mat_vec(_LMSP_TO_ICTCP, [_pq_encode(c) for c in lms])


def delta_e_itp(ictcp1: Sequence[float], ictcp2: Sequence[float]) -> float:
    """ITU-R BT.2124: 720 * sqrt(dI^2 + dT^2 + dP^2), T = 0.5 Ct, P = Cp."""
    di = ictcp1[0] - ictcp2[0]
    dt = 0.5 * (ictcp1[1] - ictcp2[1])
    dp = ictcp1[2] - ictcp2[2]
    return 720.0 * math.sqrt(di * di + dt * dt + dp * dp)

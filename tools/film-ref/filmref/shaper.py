"""Input shaper of the film tables (WP 6.2).  Stdlib only.

A 3D LUT sampled uniformly in scene-linear would spend almost every node on
highlights. The film tables are indexed by a LOG-like code instead; the
shaper maps DaVinci Wide Gamut scene-linear values to that code.

Shipped kind (format v1): ``davinci_intermediate`` — the published DaVinci
Intermediate curve (Blackmagic, DaVinci Resolve 17 Wide Gamut Intermediate
whitepaper). Why this one (docs/FILM_PACK_FORMAT.md, "Shaper"):

* it is plan D2's log signal: the 6.3 GPU stage already carries DI-encoded
  DWG, so the table can be indexed by the working code directly;
* code 0..1 covers linear 0 .. ~100 (+9.1 EV over mid grey 0.18); the
  required -8 .. +8 EV range (0.000703 .. 46.08) lands on code
  ~0.0073 .. ~0.918 (mid grey 0.336), i.e. ~91 % of the table; at 49^3 the
  0 .. +8 EV half has ~28 intervals (~0.29 EV each);
* the linear toe reaches exactly 0 at linear 0, so black is a grid node and
  no clamp offset is needed.

Values outside the code domain [0, 1] are clamped by the table lookup
(negative DWG components and > ~100 linear); the film output there is the
edge of the table (diagnostic patches only, see FILM_REFERENCE.md).
"""

from __future__ import annotations

import math

DI = "davinci_intermediate"
KINDS = (DI,)

# DaVinci Intermediate constants (whitepaper).
_DI_A = 0.0075
_DI_B = 7.0
_DI_C = 0.07329248
_DI_M = 10.44426855
_DI_LIN_CUT = 0.00262409
_DI_LOG_CUT = 0.02740668


def di_encode(x: float) -> float:
    """DWG scene-linear -> DaVinci Intermediate code."""
    if x <= _DI_LIN_CUT:
        return x * _DI_M
    return (math.log2(x + _DI_A) + _DI_B) * _DI_C


def di_decode(c: float) -> float:
    """DaVinci Intermediate code -> DWG scene-linear."""
    if c <= _DI_LOG_CUT:
        return c / _DI_M
    return 2.0 ** (c / _DI_C - _DI_B) - _DI_A


def encode(kind: str, x: float) -> float:
    if kind == DI:
        return di_encode(x)
    raise ValueError(f"unknown shaper kind {kind!r}")


def decode(kind: str, c: float) -> float:
    if kind == DI:
        return di_decode(c)
    raise ValueError(f"unknown shaper kind {kind!r}")


def describe(kind: str = DI) -> dict:
    """The manifest record of a shaper (pack 'input.shaper')."""
    if kind != DI:
        raise ValueError(f"unknown shaper kind {kind!r}")
    return {"kind": DI, "domain": [0, 1], "clamp": "edge"}


def ev_to_code(kind: str, ev: float, mid_grey: float = 0.18) -> float:
    return encode(kind, mid_grey * 2.0 ** ev)

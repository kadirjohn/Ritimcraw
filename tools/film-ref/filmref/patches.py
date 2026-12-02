"""Synthetic patch set (definition, not data) for the film reference.

All values are scene-linear DaVinci Wide Gamut (plan D2), D65 white, 18 %
mid grey = 0.18. They are computed here from closed forms (EV ladders,
chromaticities, sRGB 8-bit codes of public colour-checker style tones) and
written to tools/film-ref/patches.json by `python3 -m filmref.patches`; the
unit tests keep the JSON and this builder in lock-step.

Groups
  gray_ladder       -8 ... +8 EV around 0.18 in 0.5 EV steps (SDR <= 1.0 < HDR)
  neutral_gradient  linear 0 ... 1 in 1/16 steps
  primaries         Rec.709 / BT.2020 primaries + secondaries (inside DWG)
  dwg_edge          DWG RGB mixes at 90 % (near, inside DWG) and 110 % (outside,
                    negative components) of the way from white to each primary
  spectral_locus    monochromatic-edge chromaticities (visible-gamut edge)
  (required = in DWG gamut; out-of-gamut patches are diagnostic only)
  memory            skin tones, sky blue, foliage, ... at -2 / 0 / +2 EV
  hdr_saturated     bright saturated light (> 1.0)
"""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from filmref import colour_math as cm  # type: ignore
else:
    from . import colour_math as cm

SCHEMA = "ritimcraw.filmref.patches/1"
MID_GREY = 0.18
DECIMALS = 9

# Spectral-locus chromaticities (CIE 1931 2 deg, rounded to 4 decimals).
_LOCUS = {
    "locus_470nm": (0.1241, 0.0578),
    "locus_500nm": (0.0082, 0.5384),
    "locus_520nm": (0.0743, 0.8338),
    "locus_580nm": (0.5125, 0.4866),
    "locus_610nm": (0.6658, 0.3340),
}

# Colour-checker style tones as sRGB 8-bit codes (public reference values).
_MEMORY = {
    "skin_dark": (115, 82, 68),
    "skin_light": (194, 150, 130),
    "skin_deep": (92, 58, 40),
    "skin_medium": (168, 117, 88),
    "sky_blue": (98, 122, 157),
    "foliage": (87, 108, 67),
    "bluish_green": (103, 189, 170),
    "orange": (214, 126, 44),
    "purplish_blue": (80, 91, 166),
}

_SECONDARIES = {
    "red": (1, 0, 0), "green": (0, 1, 0), "blue": (0, 0, 1),
    "cyan": (0, 1, 1), "magenta": (1, 0, 1), "yellow": (1, 1, 0),
}


def _r(v: float) -> float:
    r = round(v, DECIMALS)
    return 0.0 if r == 0 else r


def _patch(pid, group, rgb, required, source, **extra):
    rgb = [_r(c) for c in rgb]
    p = {"id": pid, "group": group, "dwg_linear": rgb, "required": required, "source": source}
    p["range"] = "hdr" if max(rgb) > 1.0 else "sdr"
    p["in_dwg_gamut"] = min(rgb) >= 0.0
    # Contract rule: only in-DWG-gamut patches can be required; out-of-gamut
    # (negative component) patches are diagnostic (must stay finite).
    p["required"] = bool(required and p["in_dwg_gamut"])
    p.update(extra)
    return p


def _ev_label(ev: float) -> str:
    return ("+" if ev >= 0 else "-") + f"{abs(ev):.1f}"


def build_patches() -> list[dict]:
    out: list[dict] = []
    # 1. grey ladder
    for i in range(-16, 17):
        ev = i / 2.0
        v = MID_GREY * 2.0 ** ev
        out.append(_patch(f"gray_ev{_ev_label(ev)}", "gray_ladder", (v, v, v), True,
                          {"kind": "ev", "ev": ev, "mid_grey": MID_GREY}))
    # 2. neutral gradient
    for i in range(17):
        v = i / 16.0
        out.append(_patch(f"neutral_{i:02d}of16", "neutral_gradient", (v, v, v), True,
                          {"kind": "linear", "value": v}))
    # 3. Rec.709 / BT.2020 primaries + secondaries at half linear drive
    for space in ("rec709", "rec2020"):
        m = cm.rgb_to_rgb_matrix(space, "dwg")
        for name, rgb in _SECONDARIES.items():
            drive = [0.5 * c for c in rgb]
            out.append(_patch(f"{space}_{name}", "primaries", cm.mat_vec(m, drive), True,
                              {"kind": "rgb_linear", "space": space, "rgb": drive}))
    # 4. near / outside the DWG primaries, built in DWG RGB itself (the DWG
    #    blue primary has y < 0, so an xyY construction is meaningless there):
    #    rgb = 0.25 * (k * e_i + (1 - k) * (1, 1, 1)); k = 0.9 near, 1.1 outside.
    for idx, name in enumerate(("red", "green", "blue")):
        for tag, k in (("near", 0.9), ("outside", 1.1)):
            rgb = [0.25 * ((k if j == idx else 0.0) + (1.0 - k)) for j in range(3)]
            out.append(_patch(f"dwg_{tag}_{name}", "dwg_edge", rgb, True,
                              {"kind": "dwg_mix", "primary": name, "k": k, "scale": 0.25}))
    # 5. spectral locus (Y = 0.10)
    for name, xy in _LOCUS.items():
        out.append(_patch(name, "spectral_locus", cm.xyy_to_dwg(xy, 0.10), True,
                          {"kind": "xyY", "xy": list(xy), "Y": 0.10}))
    # 6. memory colours at -2 / 0 / +2 EV
    m709 = cm.rgb_to_rgb_matrix("rec709", "dwg")
    for name, code in _MEMORY.items():
        base = [cm.srgb8_to_linear(c) for c in code]
        for ev in (-2.0, 0.0, 2.0):
            lin = [c * 2.0 ** ev for c in base]
            out.append(_patch(f"{name}_ev{_ev_label(ev)}", "memory", cm.mat_vec(m709, lin), True,
                              {"kind": "srgb8", "code": list(code), "ev": ev}))
    # 7. HDR saturated (Rec.709 linear drive 4.0)
    for name in ("red", "green", "blue", "yellow"):
        drive = [4.0 * c for c in _SECONDARIES[name]]
        out.append(_patch(f"hdr_rec709_{name}", "hdr_saturated", cm.mat_vec(m709, drive), True,
                          {"kind": "rgb_linear", "space": "rec709", "rgb": drive}))
    orange = [4.0 * cm.srgb8_to_linear(c) for c in _MEMORY["orange"]]
    out.append(_patch("hdr_orange", "hdr_saturated", cm.mat_vec(m709, orange), True,
                      {"kind": "srgb8", "code": list(_MEMORY["orange"]), "ev": 2.0}))
    return out


def build_document() -> dict:
    patches = build_patches()
    ids = [p["id"] for p in patches]
    assert len(ids) == len(set(ids)), "duplicate patch ids"
    return {
        "schema": SCHEMA,
        "space": {
            "name": "DaVinci Wide Gamut",
            "encoding": "scene-linear",
            "white": "D65",
            "mid_grey": MID_GREY,
            "dwg_to_xyz": [[_r(v) for v in row] for row in cm.DWG_TO_XYZ],
        },
        "order": "rows in this order form the reference input image (1 x N x 3, float32)",
        "count": len(patches),
        "patches": patches,
    }


def dumps(doc: dict) -> str:
    return json.dumps(doc, indent=1, ensure_ascii=True) + "\n"


def default_path() -> Path:
    return Path(__file__).resolve().parents[1] / "patches.json"


def load(path: Path | None = None) -> dict:
    return json.loads((path or default_path()).read_text())


def input_rows(doc: dict) -> list[list[float]]:
    return [p["dwg_linear"] for p in doc["patches"]]


if __name__ == "__main__":
    target = Path(sys.argv[1]) if len(sys.argv) > 1 else default_path()
    target.write_text(dumps(build_document()))
    print(f"wrote {target} ({build_document()['count']} patches)")

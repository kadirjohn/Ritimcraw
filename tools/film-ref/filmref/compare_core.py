"""Patch-wise comparison against a golden (the shared tolerance contract).

Pure stdlib so the same numbers can be reproduced on any machine; the C++ /
Kotlin ports implement the identical rule (docs/FILM_REFERENCE.md).
"""

from __future__ import annotations

import json
import math
from pathlib import Path

from . import colour_math as cm
from .paths import TOOLS_DIR

CONTRACT_PATH = TOOLS_DIR / "contract.json"
LIMIT_KEYS = ("de2000_max", "de2000_mean", "de_itp_max", "atol", "rtol")


def load_contract(path: Path = CONTRACT_PATH) -> dict:
    return json.loads(Path(path).read_text())


def tier_limits(tier: str, contract: dict | None = None) -> dict:
    contract = contract or load_contract()
    if tier not in contract["tiers"]:
        raise KeyError(f"unknown tier {tier!r}; known: {sorted(contract['tiers'])}")
    t = contract["tiers"][tier]
    return {k: float(t[k]) for k in LIMIT_KEYS}


def compare_patch(want, got, limits: dict) -> dict:
    fw, fg = all(map(math.isfinite, want)), all(map(math.isfinite, got))
    r = {"want": list(want), "got": list(got), "finite": fw and fg}
    if not r["finite"]:
        r.update(de2000=math.inf, de_itp=math.inf, abs_err=[math.inf] * 3,
                 abs_ok=False, ok=False, both_nonfinite=not fw and not fg)
        return r
    de = cm.delta_e2000(cm.dwg_to_lab(want), cm.dwg_to_lab(got))
    itp = cm.delta_e_itp(cm.dwg_to_ictcp(want), cm.dwg_to_ictcp(got))
    errs = [abs(g - w) for g, w in zip(got, want)]
    abs_ok = all(e <= limits["atol"] + limits["rtol"] * abs(w) for e, w in zip(errs, want))
    ok = abs_ok and de <= limits["de2000_max"] and itp <= limits["de_itp_max"]
    r.update(de2000=de, de_itp=itp, abs_err=errs, abs_ok=abs_ok, ok=ok)
    return r


def compare(want_rows, got_rows, patches: list[dict], limits: dict) -> dict:
    if len(want_rows) != len(patches) or len(got_rows) != len(patches):
        raise ValueError(
            f"row count mismatch: patches={len(patches)} want={len(want_rows)} got={len(got_rows)}")
    rows = []
    failed_required, failed_diag = [], []
    req_de = []
    for p, w, g in zip(patches, want_rows, got_rows):
        r = compare_patch(w, g, limits)
        r.update(id=p["id"], group=p["group"], required=bool(p["required"]))
        if r["required"]:
            if r["finite"]:
                req_de.append(r["de2000"])
            if not r["ok"]:
                failed_required.append(p["id"])
        else:
            # Diagnostic: only a one-sided non-finite value is a failure.
            r["ok"] = r["finite"] or r.get("both_nonfinite", False)
            if not r["ok"]:
                failed_diag.append(p["id"])
        rows.append(r)
    finite = [r for r in rows if r["finite"]]
    mean_req = sum(req_de) / len(req_de) if req_de else 0.0
    mean_ok = mean_req <= limits["de2000_mean"]
    summary = {
        "patches": len(rows),
        "required": sum(1 for r in rows if r["required"]),
        "failed_required": failed_required,
        "failed_diagnostic": failed_diag,
        "de2000_mean_required": mean_req,
        "de2000_mean_ok": mean_ok,
        "de2000_max": max((r["de2000"] for r in finite), default=0.0),
        "de_itp_max": max((r["de_itp"] for r in finite), default=0.0),
        "abs_max": max((max(r["abs_err"]) for r in finite), default=0.0),
        "limits": limits,
    }
    summary["pass"] = not failed_required and not failed_diag and mean_ok
    return {"summary": summary, "rows": rows}


def format_report(report: dict, label: str = "", show: str = "fail") -> str:
    s = report["summary"]
    head = (f"{label + ': ' if label else ''}{'PASS' if s['pass'] else 'FAIL'}  "
            f"patches={s['patches']} required={s['required']}  "
            f"dE2000 mean(req)={s['de2000_mean_required']:.4g} max={s['de2000_max']:.4g}  "
            f"dE_ITP max={s['de_itp_max']:.4g}  abs max={s['abs_max']:.4g}")
    lines = [head]
    if not s["de2000_mean_ok"]:
        lines.append(f"  mean dE2000 over required patches {s['de2000_mean_required']:.4g} "
                     f"> {s['limits']['de2000_mean']}")
    for r in report["rows"]:
        if show == "all" or (show == "fail" and not r["ok"]):
            tag = "ok  " if r["ok"] else ("FAIL" if r["required"] else "diag")
            lines.append(
                f"  {tag} {r['id']:<22} {r['group']:<16} dE2000={r['de2000']:.4g} "
                f"dE_ITP={r['de_itp']:.4g} abs=[{', '.join(f'{e:.3g}' for e in r['abs_err'])}]"
                f" want=[{', '.join(f'{v:.6g}' for v in r['want'])}]"
                f" got=[{', '.join(f'{v:.6g}' for v in r['got'])}]")
    return "\n".join(lines)

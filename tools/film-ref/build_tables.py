#!/usr/bin/env python3
"""Bake per-pixel film tables from the local reference.  Ritimcraw WP 6.2.

    python3 tools/film-ref/build_tables.py [--pairs FR-A,FR-C] [--size 49]
        [--interpolation tetrahedral] [--value-encoding log2] [--out DIR]
    python3 tools/film-ref/build_tables.py --sweep 17,33,49,65    # measure only, writes nothing

For every stock pair the pinned reference runs in its deterministic per-pixel
mode (same parameters as generate.py: grain / halation / diffusion / auto
exposure OFF) on the nodes of an N^3 grid:

    node code (DaVinci Intermediate, 0..1)  --DI decode-->  DWG scene-linear
        --reference (DWG in, CAT16 to the film illuminant inside)-->  DWG linear print/scan
        --value encoding (log2)-->  float16 table (red fastest)

The table is then VALIDATED: evaluated on the CPU (shaper -> tetrahedral ->
decode, the 6.3 GPU lookup) on tools/film-ref/patches.json and compared with
the 6.1 goldens at the contract's `table` tier. A pair that fails is not
written (exit 1). Optionally a seeded hold-out set of random inputs is
compared against the reference directly (report only).

Output (never inside the repository, plan D13):

    <home>/tables/<CODE>.lut3d.f16   raw float16 LE table
    <home>/tables/index.json         per-pair descriptor + validation numbers

Feed them to tools/film-ref/pack.py to build a .rfp pack.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import generate as gen  # noqa: E402
from filmref import colour_math as cm  # noqa: E402
from filmref import compare_core as cc  # noqa: E402
from filmref import golden as gd  # noqa: E402
from filmref import lut3d  # noqa: E402
from filmref import manifest as mf  # noqa: E402
from filmref import paths  # noqa: E402
from filmref import patches as pt  # noqa: E402
from filmref import shaper as sh  # noqa: E402

DEFAULT_SIZE = 49
DEFAULT_INTERP = "tetrahedral"
DEFAULT_ENCODING = "log2"
TABLE_SUFFIX = ".lut3d.f16"
INDEX_NAME = "index.json"
INDEX_SCHEMA = "ritimcraw.filmref.tables/1"


def log(msg: str) -> None:
    print(f"[film-ref tables] {msg}", flush=True)


def reexec_in_venv(home: Path) -> None:
    vpy = paths.venv_python(home)
    if not vpy.exists():
        raise SystemExit(f"no reference venv at {vpy}; run tools/film-ref/setup.sh first")
    if Path(sys.prefix).resolve() != paths.venv_dir(home).resolve():
        os.execv(str(vpy), [str(vpy), "-I", str(Path(__file__).resolve()), *sys.argv[1:]])


def tables_dir(home: Path) -> Path:
    return home / "tables"


def table_descriptor(code: str, size: int, interpolation: str, value_encoding: str) -> dict:
    """The pack-format table descriptor (offsets/hashes are filled by the pack writer)."""
    return {"id": f"{code}.lut3d", "kind": "lut3d", "size": size, "channels": 3, "dtype": "float16le",
            "layout": "rgb_r_fastest", "interpolation": interpolation, "value_encoding": value_encoding,
            "shaper": sh.describe(sh.DI)}


def evaluate(table, size, rows, interpolation, value_encoding):
    return lut3d.apply(table, size, rows, kind=sh.DI, interpolation=interpolation, value_encoding=value_encoding)


def summarize(report: dict) -> dict:
    s = report["summary"]
    req = [r for r in report["rows"] if r["required"] and r["finite"]]
    return {
        "tier": "table", "pass": bool(s["pass"]), "patches": s["patches"], "required": s["required"],
        "de2000_mean": round(s["de2000_mean_required"], 4),
        "de2000_max": round(max((r["de2000"] for r in req), default=0.0), 4),
        "de_itp_max": round(max((r["de_itp"] for r in req), default=0.0), 4),
        "abs_max": round(max((max(r["abs_err"]) for r in req), default=0.0), 5),
        "failed_required": s["failed_required"],
    }


def holdout_inputs(count: int, seed: int = 6202) -> list[list[float]]:
    """Seeded random DWG inputs: log-uniform -8..+8 EV luminance, random in-gamut chroma."""
    rng = random.Random(seed)
    rows = []
    for _ in range(count):
        ev = rng.uniform(-8.0, 8.0)
        w = [rng.random() ** 1.5 for _ in range(3)]
        mx = max(w) or 1.0
        rows.append([0.18 * 2.0 ** ev * c / mx for c in w])
    return rows


def holdout_stats(want, got) -> dict:
    des = sorted(cm.delta_e2000(cm.dwg_to_lab(w), cm.dwg_to_lab(g)) for w, g in zip(want, got))
    n = len(des)
    return {"count": n, "de2000_mean": round(sum(des) / n, 4), "de2000_p99": round(des[int(0.99 * (n - 1))], 4),
            "de2000_max": round(des[-1], 4)}


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--home", type=Path, default=None)
    ap.add_argument("--pairs", default="all")
    ap.add_argument("--size", type=int, default=DEFAULT_SIZE)
    ap.add_argument("--interpolation", choices=lut3d.INTERPOLATIONS, default=DEFAULT_INTERP)
    ap.add_argument("--value-encoding", choices=lut3d.VALUE_ENCODINGS, default=DEFAULT_ENCODING)
    ap.add_argument("--out", type=Path, default=None, help="default <home>/tables")
    ap.add_argument("--sweep", default=None, help="comma list of sizes: measure both interpolations, write nothing")
    ap.add_argument("--holdout", type=int, default=2048, help="random hold-out inputs vs the reference (0 = off)")
    ap.add_argument("--no-reexec", action="store_true", help=argparse.SUPPRESS)
    args = ap.parse_args(argv)

    home = (args.home or paths.home()).expanduser().resolve()
    os.environ[paths.ENV_HOME] = str(home)
    if not args.no_reexec:
        reexec_in_venv(home)

    import importlib

    import numpy as np  # venv only

    manifest = mf.load(paths.manifest_path(home))
    if "reference" not in manifest or "golden" not in manifest:
        raise SystemExit("no reference/goldens in the local manifest; run setup.sh and generate.py first")
    ref = manifest["reference"]
    sys.path.insert(0, str(home / ref["python_path"]))
    importlib.invalidate_caches()
    api = importlib.import_module(ref["python_package"])

    wanted = [p for p in gen.load_pairs() if args.pairs == "all" or p["code"] in args.pairs.split(",")]
    if not wanted:
        raise SystemExit(f"no pairs match {args.pairs!r}")
    names = gen.resolve_pair_names(home, manifest, wanted)
    doc = pt.load()
    rows = pt.input_rows(doc)
    limits = cc.tier_limits("table")

    def reference(params, inputs):
        x = np.asarray(inputs, dtype=np.float32).reshape(1, -1, 3)
        return np.asarray(api.Simulator(params).process(x.copy()), dtype=np.float64).reshape(-1, 3)

    def bake(params, size, enc):
        out = reference(params, lut3d.grid_inputs(size, sh.DI))
        if not np.isfinite(out).all():
            raise SystemExit("reference returned non-finite values on the grid")
        return lut3d.quantize_half([[lut3d.encode_value(enc, float(v)) for v in r] for r in out])

    if args.sweep:
        sizes = [int(s) for s in args.sweep.split(",")]
        for code, nm in names.items():
            params = gen.build_params(api, nm["negative"], nm["print"])
            want = gd.read_rows(paths.golden_dir(home) / code)
            for size in sizes:
                table = bake(params, size, args.value_encoding)
                for interp in lut3d.INTERPOLATIONS:
                    got = evaluate(table, size, rows, interp, args.value_encoding)
                    s = summarize(cc.compare(want, got, doc["patches"], limits))
                    log(f"{code} {size}^3 {interp:<11} {args.value_encoding}: {'PASS' if s['pass'] else 'FAIL'} "
                        f"dE2000 mean={s['de2000_mean']} max={s['de2000_max']} dE_ITP max={s['de_itp_max']} "
                        f"abs max={s['abs_max']}")
        return 0

    out_dir = (args.out or tables_dir(home)).expanduser().resolve()
    paths.assert_outside_repo(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    index_path = out_dir / INDEX_NAME
    index = json.loads(index_path.read_text()) if index_path.exists() else {}
    index.update(schema=INDEX_SCHEMA, reference={k: ref[k] for k in ("source_url", "commit", "version", "license")
                                                 if k in ref}, patch_set=manifest.get("patch_set"))
    index.setdefault("pairs", {})
    hold_in = holdout_inputs(args.holdout) if args.holdout > 0 else []

    failed = []
    for code, nm in names.items():
        # A pair may need a larger grid than the default (pairs.json "size";
        # 49 passes for most pairs, the high-contrast and tungsten stocks
        # and the saturated slide films need 57 — measured per pair).
        pair_size = nm.get("size") or args.size
        t0 = time.perf_counter()
        params = gen.build_params(api, nm["negative"], nm["print"])
        table = bake(params, pair_size, args.value_encoding)
        want = gd.read_rows(paths.golden_dir(home) / code)
        got = evaluate(table, pair_size, rows, args.interpolation, args.value_encoding)
        val = summarize(cc.compare(want, got, doc["patches"], limits))
        if hold_in:
            ref_out = reference(params, hold_in).tolist()
            val["holdout"] = holdout_stats(ref_out, evaluate(table, pair_size, hold_in, args.interpolation,
                                                             args.value_encoding))
        secs = time.perf_counter() - t0
        log(f"{code}: {pair_size}^3 {args.interpolation} {args.value_encoding} -> table tier "
            f"{'PASS' if val['pass'] else 'FAIL'}  dE2000 mean={val['de2000_mean']} max={val['de2000_max']}  "
            f"dE_ITP max={val['de_itp_max']}  abs max={val['abs_max']}"
            + (f"  hold-out mean={val['holdout']['de2000_mean']} p99={val['holdout']['de2000_p99']} "
               f"max={val['holdout']['de2000_max']}" if hold_in else "") + f"  ({secs:.1f}s)")
        if not val["pass"]:
            failed.append(code)
            continue
        raw = lut3d.to_half_bytes(table)
        tpath = out_dir / f"{code}{TABLE_SUFFIX}"
        tpath.write_bytes(raw)
        gold = manifest["golden"].get(code, {})
        index["pairs"][code] = {
            "code": code, "negative": nm["negative"], "print": nm["print"],
            "negative_sha256": nm["negative_sha256"], "print_sha256": nm["print_sha256"],
            "file": tpath.name, "sha256": mf.sha256_bytes(raw), "bytes": len(raw),
            "descriptor": table_descriptor(code, pair_size, args.interpolation, args.value_encoding),
            "golden_sha256": gold.get("sha256"), "validation": val, "built_at": mf.now_iso(),
        }
    index_path.write_text(json.dumps(index, indent=1, sort_keys=True) + "\n")
    log(f"index: {index_path}")
    if failed:
        log(f"FAILED table tier (not written): {', '.join(failed)}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

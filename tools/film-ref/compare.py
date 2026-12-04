#!/usr/bin/env python3
"""Compare film outputs against the local reference goldens.  Ritimcraw WP 6.1.

    # one candidate against one golden (pair dir or .f32 file)
    python3 tools/film-ref/compare.py WANT GOT [--tier gpu] [--de2000-max X ...]

    # every pair under two roots (e.g. golden vs a regenerated copy)
    python3 tools/film-ref/compare.py --roots WANT_ROOT GOT_ROOT [--pairs all] [--tier exact]

    # integrity: golden files still match the hashes in the local manifest
    python3 tools/film-ref/compare.py --verify-manifest

Files are raw float32 LE, N x 3 rows in tools/film-ref/patches.json order,
DaVinci Wide Gamut linear. Limits come from contract.json (tier), any single
limit can be overridden. Exit code 0 = pass, 1 = fail, 2 = usage/missing.
Stdlib only.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from filmref import compare_core as cc  # noqa: E402
from filmref import golden as gd  # noqa: E402
from filmref import manifest as mf  # noqa: E402
from filmref import paths  # noqa: E402
from filmref import patches as pt  # noqa: E402


def limits_from_args(args) -> dict:
    limits = cc.tier_limits(args.tier)
    for key in cc.LIMIT_KEYS:
        v = getattr(args, key)
        if v is not None:
            limits[key] = v
    return limits


def verify_manifest(home: Path) -> int:
    m = mf.load(paths.manifest_path(home))
    golden = m.get("golden", {})
    if not golden:
        print("film-ref: no goldens recorded in the local manifest")
        return 2
    bad = 0
    for code, g in sorted(golden.items()):
        f = Path(g["file"])
        f = f if f.is_absolute() else home / f
        if not f.exists():
            print(f"  {code}: MISSING {f}")
            bad += 1
            continue
        sha = mf.sha256_file(f)
        ok = sha == g["sha256"]
        bad += 0 if ok else 1
        print(f"  {code}: {'hash ok' if ok else 'HASH MISMATCH'} {sha[:16]}")
    return 0 if bad == 0 else 1


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("want", nargs="?", type=Path)
    ap.add_argument("got", nargs="?", type=Path)
    ap.add_argument("--roots", nargs=2, type=Path, metavar=("WANT_ROOT", "GOT_ROOT"))
    ap.add_argument("--pairs", default="all")
    ap.add_argument("--verify-manifest", action="store_true")
    ap.add_argument("--home", type=Path, default=None)
    ap.add_argument("--patches", type=Path, default=None, help="patch set (default tools/film-ref/patches.json)")
    ap.add_argument("--tier", default="gpu", help="contract tier: exact | table | gpu")
    for key in cc.LIMIT_KEYS:
        ap.add_argument("--" + key.replace("_", "-"), dest=key, type=float, default=None)
    ap.add_argument("--show", choices=("fail", "all", "none"), default="fail")
    ap.add_argument("--json", type=Path, default=None, help="write the full report as JSON")
    args = ap.parse_args(argv)

    home = (args.home or paths.home()).expanduser()
    if args.verify_manifest:
        return verify_manifest(home)

    doc = pt.load(args.patches)
    patches = doc["patches"]
    limits = limits_from_args(args)

    jobs: list[tuple[str, Path, Path]] = []
    if args.roots:
        want_root, got_root = args.roots
        codes = sorted(p.name for p in want_root.iterdir() if (p / gd.OUTPUT_NAME).exists()) \
            if want_root.exists() else []
        if args.pairs != "all":
            codes = [c for c in codes if c in args.pairs.split(",")]
        if not codes:
            print(f"film-ref: no goldens under {want_root}")
            return 2
        jobs = [(c, want_root / c, got_root / c) for c in codes]
    elif args.want and args.got:
        jobs = [(args.got.name, args.want, args.got)]
    else:
        ap.print_usage()
        return 2

    all_ok, reports = True, {}
    for label, want, got in jobs:
        try:
            want_rows, got_rows = gd.read_rows(want), gd.read_rows(got)
        except FileNotFoundError as exc:
            print(f"{label}: MISSING {exc.filename}")
            all_ok = False
            continue
        report = cc.compare(want_rows, got_rows, patches, limits)
        reports[label] = report
        all_ok &= report["summary"]["pass"]
        if args.show != "none":
            print(cc.format_report(report, label=f"{label} [{args.tier}]", show=args.show))
        else:
            print(cc.format_report(report, label=f"{label} [{args.tier}]", show="none").splitlines()[0])
    if args.json:
        args.json.write_text(json.dumps(reports, indent=1, default=str) + "\n")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())

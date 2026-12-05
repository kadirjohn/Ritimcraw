#!/usr/bin/env python3
"""Build / inspect / verify Ritimcraw film packs (.rfp).  WP 6.2.  Stdlib only.

    # assemble validated tables (build_tables.py output) into one pack
    python3 tools/film-ref/pack.py build [--pairs FR-A,FR-B,FR-C,FR-D] [--id ritimcraw.film.core]
                                         [--version 1] [--zlib] [--out FILE]
    # header + manifest summary (+ full integrity check)
    python3 tools/film-ref/pack.py inspect FILE
    # integrity + evaluate every table on the patch set against the goldens (table tier)
    python3 tools/film-ref/pack.py verify FILE [--tier table]
    # the shared format test vector (tools/film-ref/testvectors/filmpack_v1.txt)
    python3 tools/film-ref/pack.py vector [--write | --check]

Format: docs/FILM_PACK_FORMAT.md. Packs are written to
<home>/packs/<id>-<version>.rfp by default and NEVER inside the repository
(plan D13): a pack built from the reference carries film data.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from filmref import compare_core as cc  # noqa: E402
from filmref import filmpack as fp  # noqa: E402
from filmref import golden as gd  # noqa: E402
from filmref import lut3d  # noqa: E402
from filmref import manifest as mf  # noqa: E402
from filmref import paths  # noqa: E402
from filmref import patches as pt  # noqa: E402

VECTOR_PATH = HERE / "testvectors" / "filmpack_v1.txt"
DEFAULT_ID = "ritimcraw.film.core"
FIRST_PACK = ("FR-A", "FR-B", "FR-C", "FR-D")

INPUT = {"space": "DaVinci Wide Gamut", "white": "D65", "encoding": "scene-linear",
         "note": "no transfer function; the table's shaper maps it to the lookup code"}
OUTPUT = {"space": "DaVinci Wide Gamut", "encoding": "linear", "referred": "display",
          "note": "print/scan result of the film pair; display-referred, no further tone map (plan 6.3)"}


def packs_dir(home: Path) -> Path:
    return home / "packs"


def license_records(reference: dict) -> list[dict]:
    """Licence names + text hashes from the local manifest (setup.py records them).

    The top-level LICENSE file is the code licence; the other recorded file
    is the data (profile) licence, which is the one a pack's tables inherit.
    """
    lic = reference.get("license", {})
    out = []
    for fname, sha in sorted(lic.get("files", {}).items()):
        applies = "code" if fname == "LICENSE" else "data"
        out.append({"name": lic.get(applies, "unknown"), "applies_to": applies, "file": fname, "sha256": sha})
    return out


def build(args) -> int:
    home = (args.home or paths.home()).expanduser().resolve()
    tdir = (args.tables or home / "tables").expanduser().resolve()
    index_path = tdir / "index.json"
    if not index_path.exists():
        print(f"pack: no tables index at {index_path}; run build_tables.py first")
        return 2
    index = json.loads(index_path.read_text())
    codes = FIRST_PACK if args.pairs == "first" else (
        sorted(index["pairs"]) if args.pairs == "all" else args.pairs.split(","))
    ref = index.get("reference", {})
    if not ref.get("source_url") or not ref.get("commit"):
        print("pack: tables index has no reference source/commit")
        return 2
    pairs, tables = [], []
    for code in codes:
        e = index["pairs"].get(code)
        if e is None:
            print(f"pack: {code} has no table in {tdir}")
            return 2
        if not e.get("validation", {}).get("pass"):
            print(f"pack: {code} did not pass the table tier; refusing to pack it")
            return 1
        raw = (tdir / e["file"]).read_bytes()
        if mf.sha256_bytes(raw) != e["sha256"]:
            print(f"pack: {code} table hash does not match the index")
            return 1
        tables.append((e["descriptor"], raw))
        val = {k: v for k, v in e["validation"].items() if k != "failed_required"}
        # A slide pair has no print (scanned directly): the name is the stock alone.
        label = e["negative"] if e.get("print") is None else f"{e['negative']} / {e['print']}"
        pairs.append({
            "code": code,
            "display_name": {"en": label},
            "negative_sha256": e["negative_sha256"], "print_sha256": e.get("print_sha256"),
            "input": INPUT, "output": OUTPUT, "table": e["descriptor"]["id"],
            "validation": val, "golden_sha256": e.get("golden_sha256"),
        })
    manifest = {
        "schema": fp.SCHEMA,
        "pack": {"id": args.id, "version": args.version, "created": mf.now_iso(),
                 "generator": "ritimcraw tools/film-ref/pack.py"},
        "source": {"url": ref["source_url"], "commit": ref["commit"], "version": ref.get("version", "")},
        "licenses": license_records(ref),
        "patch_set": index.get("patch_set"),
        "pairs": pairs,
    }
    data = fp.write_pack(manifest, tables, "zlib" if args.zlib else "none")
    fp.read_pack(data)  # round-trip before it leaves this process
    out = (args.out or packs_dir(home) / f"{args.id}-{args.version}{fp.EXTENSION}").expanduser().resolve()
    paths.assert_outside_repo(out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(data)
    print(f"pack: wrote {out}  {len(data)} bytes  pairs={','.join(codes)}  sha256={fp.sha256_hex(data)[:16]}")
    return 0


def inspect(args) -> int:
    try:
        pack = fp.read_pack(Path(args.file).read_bytes())
    except fp.PackError as exc:
        print(f"pack: INVALID {exc.code}: {exc.detail}")
        return 1
    m = pack.manifest
    print(f"format {pack.major}.{pack.minor}  id={m['pack']['id']}  version={m['pack']['version']}  "
          f"source={m['source']['url']}@{m['source']['commit'][:12]}")
    for lic in m["licenses"]:
        print(f"  licence: {lic['name']} ({lic.get('applies_to', '?')}) sha256={lic['sha256'][:16]}")
    tables = {t["id"]: t for t in m["tables"]}
    for p in m["pairs"]:
        t = tables[p["table"]]
        v = p.get("validation", {})
        print(f"  {p['code']}: {t['size']}^3 {t['interpolation']} {t['value_encoding']} shaper={t['shaper']['kind']} "
              f"{t['compression']} {t['stored_length']}B" + (
                  f"  table tier {'PASS' if v.get('pass') else 'FAIL'} dE2000 mean={v.get('de2000_mean')} "
                  f"max={v.get('de2000_max')}" if v else ""))
    return 0


def verify(args) -> int:
    try:
        pack = fp.read_pack(Path(args.file).read_bytes())
    except fp.PackError as exc:
        print(f"pack: INVALID {exc.code}: {exc.detail}")
        return 1
    home = (args.home or paths.home()).expanduser()
    doc = pt.load()
    rows = pt.input_rows(doc)
    limits = cc.tier_limits(args.tier)
    tables = {t["id"]: t for t in pack.manifest["tables"]}
    ok = True
    for p in pack.manifest["pairs"]:
        t = tables[p["table"]]
        gdir = paths.golden_dir(home) / p["code"]
        if not (gdir / gd.OUTPUT_NAME).exists():
            print(f"  {p['code']}: no local golden, integrity only")
            continue
        table = lut3d.from_half_bytes(pack.tables[t["id"]])
        got = lut3d.apply(table, t["size"], rows, interpolation=t["interpolation"], value_encoding=t["value_encoding"])
        rep = cc.compare(gd.read_rows(gdir), got, doc["patches"], limits)
        ok &= rep["summary"]["pass"]
        print(cc.format_report(rep, label=f"{p['code']} [{args.tier}]", show="fail"))
    print("pack: OK" if ok else "pack: FAILED")
    return 0 if ok else 1


def vector(args) -> int:
    text = fp.vector_text()
    if args.write:
        VECTOR_PATH.parent.mkdir(parents=True, exist_ok=True)
        VECTOR_PATH.write_text(text)
        print(f"pack: wrote {VECTOR_PATH}")
        return 0
    if args.check:
        same = VECTOR_PATH.exists() and VECTOR_PATH.read_text() == text
        print("pack: vector up to date" if same else "pack: vector DIFFERS from the writer")
        return 0 if same else 1
    sys.stdout.write(text)
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--home", type=Path, default=None)
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("--tables", type=Path, default=None)
    b.add_argument("--pairs", default="first", help="'first' (FR-A..D), 'all' or a comma list")
    b.add_argument("--id", default=DEFAULT_ID)
    b.add_argument("--version", default="1")
    b.add_argument("--zlib", action="store_true")
    b.add_argument("--out", type=Path, default=None)
    i = sub.add_parser("inspect")
    i.add_argument("file", type=Path)
    v = sub.add_parser("verify")
    v.add_argument("file", type=Path)
    v.add_argument("--tier", default="table")
    t = sub.add_parser("vector")
    g = t.add_mutually_exclusive_group()
    g.add_argument("--write", action="store_true")
    g.add_argument("--check", action="store_true")
    args = ap.parse_args(argv)
    return {"build": build, "inspect": inspect, "verify": verify, "vector": vector}[args.cmd](args)


if __name__ == "__main__":
    sys.exit(main())

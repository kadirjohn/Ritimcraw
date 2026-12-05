#!/usr/bin/env python3
"""Generate film reference goldens for the Ritimcraw patch set.  WP 6.1.

    python3 tools/film-ref/generate.py [--pairs FR-A,FR-C] [--into DIR] [--home DIR]

Runs the pinned local reference (set up by setup.py) in its deterministic
per-pixel mode (spatial and stochastic effects off: no grain, no halation,
no diffusion, no auto exposure) on tools/film-ref/patches.json and writes

    <home>/golden/<CODE>/output.f32   float32 LE, N x 3, patches.json order
    <home>/golden/<CODE>/meta.json    spaces, shape, hash, params snapshot

and records names/hashes in <home>/manifest.json. With --into DIR the outputs
go to DIR instead and the manifest is NOT touched (used for the regeneration
self-check in the desktop gate).

Input:  DaVinci Wide Gamut scene-linear (no CCTF), passed to the reference
        by its named primaries; the reference converts to XYZ itself and
        adapts the D65 input white to the film's reference illuminant.
Output: DaVinci Wide Gamut linear (no CCTF), reference default output gamut
        compression, nothing clipped by us.
"""

from __future__ import annotations

import argparse
import dataclasses
import importlib
import json
import os
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from filmref import golden as gd  # noqa: E402
from filmref import manifest as mf  # noqa: E402
from filmref import paths  # noqa: E402
from filmref import patches as pt  # noqa: E402

PAIRS_PATH = HERE / "pairs.json"
DWG_NAME = "DaVinci Wide Gamut"
INPUT_SPACE = f"{DWG_NAME}, scene-linear (no CCTF)"
OUTPUT_SPACE = f"{DWG_NAME}, linear (no CCTF)"


def log(msg: str) -> None:
    print(f"[film-ref generate] {msg}", flush=True)


def reexec_in_venv(home: Path) -> None:
    vpy = paths.venv_python(home)
    if not vpy.exists():
        raise SystemExit(f"no reference venv at {vpy}; run tools/film-ref/setup.sh first")
    if Path(sys.prefix).resolve() != paths.venv_dir(home).resolve():
        os.execv(str(vpy), [str(vpy), "-I", str(Path(__file__).resolve()), *sys.argv[1:]])


def load_pairs(path: Path = PAIRS_PATH) -> list[dict]:
    return json.loads(Path(path).read_text())["pairs"]


def resolve_pair_names(home: Path, manifest: dict, pairs: list[dict]) -> dict:
    """Map each pair's profile hashes to profile names in the pinned clone.

    print_sha256 null = a slide (reversal) stock: simulated as a direct scan
    of the film itself, no print (the reference's own photo_params path for
    positives — io.scan_film = True).
    """
    profiles = home / manifest["reference"]["profiles_dir"]
    by_hash = {mf.sha256_file(f): f.stem for f in sorted(profiles.glob("*.json"))}
    out = {}
    for p in pairs:
        neg = by_hash.get(p["negative_sha256"])
        prn = None if p.get("print_sha256") is None else by_hash.get(p["print_sha256"])
        if not neg or (p.get("print_sha256") is not None and not prn):
            raise SystemExit(f"{p['code']}: profile hash not found at the pinned commit "
                             f"(negative={'ok' if neg else 'missing'}, print={'ok' if prn else 'missing'})")
        out[p["code"]] = {"negative": neg, "print": prn,
                          "negative_sha256": p["negative_sha256"], "print_sha256": p.get("print_sha256")}
        if p.get("size"):
            out[p["code"]]["size"] = int(p["size"])
    return out


def jsonable(obj):
    return json.loads(json.dumps(obj, default=lambda o: o.tolist() if hasattr(o, "tolist") else str(o)))


def build_params(api, neg: str, prn: str | None):
    """Deterministic per-pixel reference params. [prn] None = a slide film, scanned directly."""
    # The params object always carries a print profile (the reference loads one unconditionally);
    # for a slide film the reference's own default paper is the placeholder and io.scan_film
    # bypasses it (never a stock name in the repo — the naming rule).
    params = api.init_params(film_profile=neg, print_profile=prn) if prn else api.init_params(film_profile=neg)
    params.debug.lut_mode = True                 # deterministic per-pixel path
    params.debug.deactivate_spatial_effects = True
    params.debug.deactivate_stochastic_effects = True
    params.film_render.grain.active = False      # explicit: grain OFF
    params.film_render.halation.active = False   # explicit: halation OFF
    params.camera.auto_exposure = False
    params.camera.exposure_compensation_ev = 0.0
    params.io.input_color_space = DWG_NAME
    params.io.input_cctf_decoding = False
    params.io.output_color_space = DWG_NAME
    params.io.output_cctf_encoding = False
    params.io.upscale_factor = 1.0
    params.io.crop = False
    # A slide film has no print: the reversal film itself is scanned. The reference's
    # own io.scan_film switch (photo_params uses it for positives; Klipp's exporter sets
    # it from the profile type too).
    params.io.scan_film = prn is None
    return api.digest_params(params)


def snapshot(params) -> dict:
    keep = {}
    for section in ("io", "debug", "settings", "camera", "enlarger", "scanner"):
        keep[section] = jsonable(dataclasses.asdict(getattr(params, section)))
    keep["film_render"] = {
        "grain_active": params.film_render.grain.active,
        "halation_active": params.film_render.halation.active,
        "dir_couplers": jsonable(dataclasses.asdict(params.film_render.dir_couplers)),
    }
    return keep


def input_matrix(pkg_name: str, params) -> tuple[str, list] | tuple[None, None]:
    """DWG -> XYZ matrix as the reference applies it (CAT16 to the film's illuminant)."""
    try:
        import numpy as np
        import colour
        su = importlib.import_module(f"{pkg_name}.utils.spectral_upsampling")
        label = params.film.info.reference_illuminant
        xy = su._illuminant_to_xy(label)
        m = colour.RGB_to_XYZ(np.eye(3), colourspace=DWG_NAME, illuminant=xy,
                              chromatic_adaptation_transform="CAT16").T
        return str(label), [[round(float(v), 9) for v in row] for row in m]
    except Exception as exc:  # provenance only; never blocks generation
        log(f"note: input matrix not recorded ({exc.__class__.__name__}: {exc})")
        return None, None


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--home", type=Path, default=None)
    ap.add_argument("--pairs", default="all", help="comma list of pair codes or 'all'")
    ap.add_argument("--into", type=Path, default=None, help="write here instead of <home>/golden; manifest untouched")
    ap.add_argument("--pairs-file", type=Path, default=PAIRS_PATH, help=argparse.SUPPRESS)
    ap.add_argument("--no-reexec", action="store_true", help=argparse.SUPPRESS)  # unit tests
    args = ap.parse_args(argv)

    home = (args.home or paths.home()).expanduser().resolve()
    os.environ[paths.ENV_HOME] = str(home)
    if not args.no_reexec:
        reexec_in_venv(home)

    import numpy as np  # venv only

    mpath = paths.manifest_path(home)
    manifest = mf.load(mpath)
    if "reference" not in manifest:
        raise SystemExit(f"{mpath} has no reference section; run setup.sh first")
    ref = manifest["reference"]
    sys.path.insert(0, str(home / ref["python_path"]))
    importlib.invalidate_caches()
    sys.modules.pop(ref["python_package"], None)
    api = importlib.import_module(ref["python_package"])

    all_pairs = load_pairs(args.pairs_file)
    wanted = [p for p in all_pairs if args.pairs == "all" or p["code"] in args.pairs.split(",")]
    if not wanted:
        raise SystemExit(f"no pairs match {args.pairs!r}")
    names = resolve_pair_names(home, manifest, wanted)

    doc = pt.load()
    patch_bytes = pt.default_path().read_bytes()
    patch_sha = mf.sha256_bytes(patch_bytes)
    image = np.asarray(pt.input_rows(doc), dtype=np.float32).reshape(1, -1, 3)

    out_root = (args.into or paths.golden_dir(home)).expanduser().resolve()
    paths.assert_outside_repo(out_root)
    record = args.into is None
    if record:
        manifest["patch_set"] = {"sha256": patch_sha, "count": doc["count"]}
        manifest.setdefault("pairs", {})
        manifest.setdefault("golden", {})

    for code, nm in names.items():
        t0 = time.perf_counter()
        params = build_params(api, nm["negative"], nm["print"])
        out = np.asarray(api.Simulator(params).process(image.copy()), dtype=np.float32).reshape(-1, 3)
        secs = time.perf_counter() - t0
        if out.shape[0] != doc["count"]:
            raise SystemExit(f"{code}: reference returned {out.shape[0]} rows, expected {doc['count']}")
        pair_dir = out_root / code
        data = gd.write_rows(pair_dir / gd.OUTPUT_NAME, out.tolist())
        sha = mf.sha256_bytes(data)
        nonfinite = int((~np.isfinite(out)).any(axis=1).sum())
        meta = {
            "code": code, "rows": int(out.shape[0]), "channels": 3, "dtype": "float32-le",
            "sha256": sha, "input_space": INPUT_SPACE, "output_space": OUTPUT_SPACE,
            "patch_set_sha256": patch_sha, "patch_ids": [p["id"] for p in doc["patches"]],
            "commit": ref["commit"], "nonfinite_rows": nonfinite,
        }
        gd.write_meta(pair_dir, meta)
        log(f"{code}: {out.shape[0]} patches in {secs:.2f}s  sha256={sha[:16]}  "
            f"range=[{float(np.nanmin(out)):.4g}, {float(np.nanmax(out)):.4g}]  nonfinite={nonfinite}")
        if record:
            label, matrix = input_matrix(ref["python_package"], params)
            entry = dict(nm)
            if label:
                entry["input_reference_illuminant"] = label
                entry["input_dwg_to_film_xyz"] = matrix
            manifest["pairs"][code] = entry
            manifest["golden"][code] = {
                "file": str((pair_dir / gd.OUTPUT_NAME).relative_to(home)) if home in pair_dir.parents else str(pair_dir / gd.OUTPUT_NAME),
                "sha256": sha, "rows": int(out.shape[0]), "channels": 3, "dtype": "float32-le",
                "input_space": INPUT_SPACE, "output_space": OUTPUT_SPACE,
                "patch_set_sha256": patch_sha, "commit": ref["commit"],
                "generated_at": mf.now_iso(), "seconds": round(secs, 3), "params": snapshot(params),
            }
    if record:
        mf.write(mpath, manifest)
        log(f"manifest updated: {mpath}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

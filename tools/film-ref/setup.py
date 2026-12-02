#!/usr/bin/env python3
"""Install the film reference locally (idempotent).  Ritimcraw WP 6.1.

    python3 tools/film-ref/setup.py [--home DIR] [--source-url URL --commit SHA]
                                    [--python python3.13] [--skip-install]

1. clones the reference at the PINNED commit into <home>/src (or re-checks an
   existing clone: refuses a dirty tree, fetches only when the commit is
   missing, detaches HEAD at the commit);
2. creates an isolated venv in <home>/venv and installs
   requirements.lock.txt (exact pins), unless the stamp says it is current;
3. writes provenance (URL, commit, version, package, licence names + file
   hashes, data file hashes, environment) into <home>/manifest.json.

The URL and commit default to the 'Kaynak' line of docs/FILM_REFERENCE.md.
Nothing is written inside the repository.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import tomllib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from filmref import manifest as mf  # noqa: E402
from filmref import paths  # noqa: E402
from filmref.source import pinned_source  # noqa: E402

LOCK = paths.TOOLS_DIR / "requirements.lock.txt"
STAMP = ".ritimcraw-stamp"
DATA_SUFFIXES = (".json", ".npy", ".npz", ".lut", ".csv", ".txt", ".icc", ".icm")


def log(msg: str) -> None:
    print(f"[film-ref setup] {msg}", flush=True)


def run(cmd, cwd=None, capture=False) -> str:
    res = subprocess.run([str(c) for c in cmd], cwd=cwd, check=True, text=True,
                         stdout=subprocess.PIPE if capture else None)
    return res.stdout.strip() if capture else ""


def git(src: Path, *args, capture=False) -> str:
    return run(["git", "-C", src, *args], capture=capture)


def ensure_clone(src: Path, url: str, commit: str) -> None:
    if (src / ".git").exists():
        dirty = git(src, "status", "--porcelain", "--untracked-files=no", capture=True)
        if dirty:
            raise SystemExit(f"reference clone {src} has local modifications; refusing:\n{dirty}")
        have = subprocess.run(["git", "-C", str(src), "cat-file", "-e", f"{commit}^{{commit}}"],
                              stderr=subprocess.DEVNULL).returncode == 0
        if not have:
            log("pinned commit not present locally, fetching")
            git(src, "fetch", "--quiet", "origin")
    else:
        if src.exists() and any(src.iterdir()):
            raise SystemExit(f"{src} exists and is not a git clone; move it away first")
        log(f"cloning into {src}")
        run(["git", "clone", "--quiet", url, src])
    # Always detach at the pinned commit (no-op when already there).
    git(src, "-c", "advice.detachedHead=false", "checkout", "--quiet", "--detach", commit)
    head = git(src, "rev-parse", "HEAD", capture=True)
    if head != commit:
        raise SystemExit(f"checkout failed: HEAD={head} expected {commit}")
    log(f"source at {commit}")


def describe_source(src: Path) -> dict:
    project = tomllib.loads((src / "pyproject.toml").read_text())["project"]
    name = re.sub(r"[^A-Za-z0-9_]", "_", project["name"])
    pkg_dir = next((p for p in (src / "src" / name, src / name) if (p / "__init__.py").exists()), None)
    if pkg_dir is None:
        raise SystemExit(f"cannot find python package '{name}' in {src}")
    profiles = next((p for p in pkg_dir.rglob("profiles") if p.is_dir() and any(p.glob("*.json"))), None)
    if profiles is None:
        raise SystemExit("cannot find the profiles directory")
    lic_code = project.get("license", {}).get("text", "unknown") if isinstance(project.get("license"), dict) else str(project.get("license", "unknown"))
    lic_files, lic_data = {}, "unknown"
    for f in sorted(src.glob("*LICENSE*")):
        lic_files[f.name] = mf.sha256_file(f)
        text = f.read_text(errors="replace")
        if re.search(r"CC[ -]BY[ -]SA[ -]4\.0|Attribution-ShareAlike 4\.0", text):
            lic_data = "CC BY-SA 4.0 (declared)"
    home = src.parent
    return {
        "source_url": git(src, "remote", "get-url", "origin", capture=True),
        "commit": git(src, "rev-parse", "HEAD", capture=True),
        "version": str(project.get("version", "unknown")),
        "python_package": name,
        "python_path": str(pkg_dir.parent.relative_to(home)),
        "profiles_dir": str(profiles.relative_to(home)),
        "license": {"code": f"{lic_code} (declared)", "data": lic_data, "files": lic_files},
    }


def data_file_hashes(src: Path, pkg_rel: str, name: str) -> dict:
    home = src.parent
    data_root = home / pkg_rel / name / "data"
    out = {}
    for f in sorted(data_root.rglob("*")):
        if f.is_file() and f.suffix.lower() in DATA_SUFFIXES:
            out[str(f.relative_to(home))] = {"sha256": mf.sha256_file(f), "bytes": f.stat().st_size}
    return out


def ensure_venv(home: Path, python: str, skip_install: bool) -> dict:
    vdir = paths.venv_dir(home)
    vpy = paths.venv_python(home)
    lock_sha = mf.sha256_file(LOCK)
    if not vpy.exists():
        exe = shutil.which(python) or python
        log(f"creating venv with {exe}")
        run([exe, "-m", "venv", *(["--without-pip"] if skip_install else []), vdir])
    stamp = vdir / STAMP
    if skip_install:
        log("--skip-install: not touching packages")
    elif stamp.exists() and stamp.read_text().strip() == lock_sha:
        log("venv packages current (stamp matches requirements.lock.txt)")
    else:
        log("installing pinned requirements")
        run([vpy, "-m", "pip", "install", "--quiet", "--disable-pip-version-check", "-r", LOCK])
        stamp.write_text(lock_sha + "\n")
    version = run([vpy, "-c", "import platform; print(platform.python_version())"], capture=True)
    has_pip = subprocess.run([str(vpy), "-c", "import pip"], stderr=subprocess.DEVNULL).returncode == 0
    frozen = run([vpy, "-m", "pip", "freeze", "--disable-pip-version-check"], capture=True) if has_pip else ""
    packages = {}
    for line in frozen.splitlines():
        if "==" in line:
            k, v = line.split("==", 1)
            packages[k] = v
    return {"python": version, "requirements_sha256": lock_sha, "packages": packages}


def run_upstream_tests(home: Path) -> str:
    src = paths.src_dir(home)
    tests = [t for t in ("tests/test_regression_baselines.py", "tests/test_pipeline_smoke.py") if (src / t).exists()]
    res = subprocess.run([str(paths.venv_python(home)), "-m", "pytest", "-q", "-p", "no:cacheprovider", *tests],
                         cwd=src, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    last = [ln for ln in res.stdout.splitlines() if ln.strip()][-1:] or ["no output"]
    summary = last[0].strip("= ").strip()
    log(f"upstream tests: {summary}")
    return summary


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--home", type=Path, default=None)
    ap.add_argument("--source-url")
    ap.add_argument("--commit")
    ap.add_argument("--python", default="python3.13")
    ap.add_argument("--skip-install", action="store_true", help="create the venv but do not pip install (tests)")
    ap.add_argument("--upstream-tests", action="store_true",
                    help="also run the reference's own regression + smoke tests and record the summary")
    args = ap.parse_args(argv)

    home = (args.home or paths.home()).expanduser().resolve()
    paths.assert_outside_repo(home)
    url, commit = args.source_url, args.commit
    if not (url and commit):
        doc_url, doc_commit = pinned_source()
        url, commit = url or doc_url, commit or doc_commit
    home.mkdir(parents=True, exist_ok=True)
    src = paths.src_dir(home)
    ensure_clone(src, url, commit)
    ref = describe_source(src)

    mpath = paths.manifest_path(home)
    manifest = mf.load(mpath)
    old_commit = manifest.get("reference", {}).get("commit")
    if old_commit and old_commit != commit:
        log(f"commit changed {old_commit[:10]} -> {commit[:10]}: dropping stale pairs/golden records")
        manifest.pop("golden", None)
        manifest.pop("pairs", None)
    ref["upstream_tests"] = manifest.get("reference", {}).get("upstream_tests", "not run")
    if old_commit != commit:
        ref["upstream_tests"] = "not run"
    manifest["reference"] = ref
    manifest["data_files"] = data_file_hashes(src, ref["python_path"], ref["python_package"])
    manifest["environment"] = ensure_venv(home, args.python, args.skip_install)
    if args.upstream_tests:
        manifest["reference"]["upstream_tests"] = run_upstream_tests(home)
    mf.write(mpath, manifest)
    log(f"manifest: {mpath}  ({len(manifest['data_files'])} data files hashed)")
    print(json.dumps({"home": str(home), "commit": commit, "version": ref["version"],
                      "python": manifest["environment"]["python"]}))
    return 0


if __name__ == "__main__":
    sys.exit(main())

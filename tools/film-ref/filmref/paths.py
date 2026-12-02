"""Local directory layout of the film reference (outside the repository).

    $RITIMCRAW_FILMREF_HOME  (default ~/.ritimcraw-dev/film-ref)
      src/                 pinned clone of the reference (read-only use)
      venv/                isolated Python environment (requirements.lock.txt)
      manifest.json        local manifest: source URL, commit, hashes, pair names
      golden/<CODE>/       output.f32 + meta.json per stock pair
"""

from __future__ import annotations

import os
from pathlib import Path

ENV_HOME = "RITIMCRAW_FILMREF_HOME"
TOOLS_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = TOOLS_DIR.parents[1]


def home() -> Path:
    env = os.environ.get(ENV_HOME)
    return Path(env).expanduser() if env else Path.home() / ".ritimcraw-dev" / "film-ref"


def src_dir(h: Path | None = None) -> Path:
    return (h or home()) / "src"


def venv_dir(h: Path | None = None) -> Path:
    return (h or home()) / "venv"


def venv_python(h: Path | None = None) -> Path:
    return venv_dir(h) / "bin" / "python"


def manifest_path(h: Path | None = None) -> Path:
    return (h or home()) / "manifest.json"


def golden_dir(h: Path | None = None) -> Path:
    return (h or home()) / "golden"


def assert_outside_repo(path: Path) -> None:
    """Refuse to write reference data anywhere inside the repository (D13)."""
    p = path.expanduser().resolve()
    root = REPO_ROOT.resolve()
    if p == root or root in p.parents:
        raise SystemExit(f"refusing to write film reference data inside the repository: {p}")

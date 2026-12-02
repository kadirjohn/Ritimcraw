"""Local manifest: read / write / validate (stdlib JSON-Schema subset).

The manifest itself lives only in the local directory (paths.manifest_path);
the repository carries manifest.schema.json and manifest.example.json.
"""

from __future__ import annotations

import datetime as _dt
import hashlib
import json
import os
import re
import tempfile
from pathlib import Path
from typing import Any

from .paths import TOOLS_DIR

SCHEMA_ID = "ritimcraw.filmref.manifest/1"
SCHEMA_PATH = TOOLS_DIR / "manifest.schema.json"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat()


def empty() -> dict:
    return {"schema": SCHEMA_ID, "updated_at": now_iso()}


def load(path: Path) -> dict:
    return json.loads(path.read_text()) if path.exists() else empty()


def write(path: Path, manifest: dict) -> None:
    """Atomic write (temp file + rename) after validation."""
    manifest["schema"] = SCHEMA_ID
    manifest["updated_at"] = now_iso()
    errors = validate(manifest)
    if errors:
        raise ValueError("manifest invalid:\n  " + "\n  ".join(errors))
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".manifest.", suffix=".tmp")
    with os.fdopen(fd, "w") as f:
        json.dump(manifest, f, indent=1, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)


# ------------------------------------------------- tiny schema validator

_TYPES = {
    "object": dict, "array": list, "string": str, "boolean": bool,
    "integer": int, "number": (int, float),
}


def _check(value: Any, schema: dict, where: str, out: list[str]) -> None:
    t = schema.get("type")
    if t is not None:
        types = t if isinstance(t, list) else [t]
        ok = False
        for name in types:
            if name == "null":
                ok = ok or value is None
            elif name in ("integer", "number") and isinstance(value, bool):
                continue
            else:
                ok = ok or isinstance(value, _TYPES[name])
        if not ok:
            out.append(f"{where}: expected {t}, got {type(value).__name__}")
            return
    if "enum" in schema and value not in schema["enum"]:
        out.append(f"{where}: {value!r} not in {schema['enum']}")
    if "const" in schema and value != schema["const"]:
        out.append(f"{where}: expected {schema['const']!r}")
    if isinstance(value, str):
        if "pattern" in schema and not re.search(schema["pattern"], value):
            out.append(f"{where}: {value!r} does not match {schema['pattern']}")
        if len(value) < schema.get("minLength", 0):
            out.append(f"{where}: shorter than {schema['minLength']}")
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            out.append(f"{where}: {value} < {schema['minimum']}")
    if isinstance(value, list):
        if len(value) < schema.get("minItems", 0):
            out.append(f"{where}: fewer than {schema['minItems']} items")
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            out.append(f"{where}: more than {schema['maxItems']} items")
        if "items" in schema:
            for i, item in enumerate(value):
                _check(item, schema["items"], f"{where}[{i}]", out)
    if isinstance(value, dict):
        for key in schema.get("required", []):
            if key not in value:
                out.append(f"{where}: missing '{key}'")
        props = schema.get("properties", {})
        extra = schema.get("additionalProperties", True)
        for key, item in value.items():
            if key in props:
                _check(item, props[key], f"{where}.{key}", out)
            elif extra is False:
                out.append(f"{where}: unexpected key '{key}'")
            elif isinstance(extra, dict):
                pat = schema.get("propertyNames", {}).get("pattern")
                if pat and not re.search(pat, key):
                    out.append(f"{where}: key {key!r} does not match {pat}")
                _check(item, extra, f"{where}.{key}", out)


def validate(manifest: dict, schema: dict | None = None) -> list[str]:
    schema = schema or json.loads(SCHEMA_PATH.read_text())
    errors: list[str] = []
    _check(manifest, schema, "$", errors)
    return errors

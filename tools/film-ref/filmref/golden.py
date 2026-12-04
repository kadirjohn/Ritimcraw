"""Golden output files: raw little-endian float32, N rows x 3 channels.

Row order = patches.json order. Kept as headerless raw floats so the C++ and
Kotlin sides can read them with one fread/ByteBuffer; shape, spaces and hash
live in the sibling meta.json and in the local manifest.
"""

from __future__ import annotations

import json
import math
import struct
from pathlib import Path

OUTPUT_NAME = "output.f32"
META_NAME = "meta.json"


def pack_rows(rows) -> bytes:
    flat = [float(c) for row in rows for c in row]
    return struct.pack(f"<{len(flat)}f", *flat)


def unpack_rows(data: bytes) -> list[list[float]]:
    if len(data) % 12:
        raise ValueError(f"float32 RGB file size {len(data)} is not a multiple of 12")
    flat = struct.unpack(f"<{len(data) // 4}f", data)
    return [list(flat[i:i + 3]) for i in range(0, len(flat), 3)]


def read_rows(path: Path) -> list[list[float]]:
    p = Path(path)
    if p.is_dir():
        p = p / OUTPUT_NAME
    return unpack_rows(p.read_bytes())


def write_rows(path: Path, rows) -> bytes:
    data = pack_rows(rows)
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    Path(path).write_bytes(data)
    return data


def write_meta(pair_dir: Path, meta: dict) -> None:
    (Path(pair_dir) / META_NAME).write_text(json.dumps(meta, indent=1, sort_keys=True) + "\n")


def read_meta(pair_dir: Path) -> dict:
    return json.loads((Path(pair_dir) / META_NAME).read_text())


def is_finite_row(row) -> bool:
    return all(math.isfinite(c) for c in row)

"""Ritimcraw film pack (.rfp) — format v1 writer/reader.  WP 6.2, stdlib only.

Normative description: docs/FILM_PACK_FORMAT.md. The app-side reader
(app/.../film/FilmPackReader.kt) implements the same rules; both sides are
locked to the shared test vector tools/film-ref/testvectors/filmpack_v1.txt.

    offset  size  field
    0       8     magic 89 52 46 50 0D 0A 1A 0A  ("\\x89RFP\\r\\n\\x1a\\n")
    8       2     format major (u16 LE) = 1
    10      2     format minor (u16 LE) = 0
    12      4     manifest length M (u32 LE)
    16      8     payload length P (u64 LE)
    24      8     reserved, zero
    32      M     manifest, UTF-8 JSON (canonical form when written here)
    32+M    P     payload: the tables, contiguous, in manifest 'tables' order
    32+M+P  32    SHA-256 of bytes [0, 32+M+P)

A pack holds DATA only when built from the local reference; this module and
its tests use synthetic tables. Packs never go into the repository or an APK
(plan D13).
"""

from __future__ import annotations

import hashlib
import json
import re
import struct
import zlib
from dataclasses import dataclass, field

MAGIC = b"\x89RFP\r\n\x1a\n"
FORMAT_MAJOR = 1
FORMAT_MINOR = 0
HEADER_SIZE = 32
TRAILER_SIZE = 32
EXTENSION = ".rfp"

SCHEMA = "ritimcraw.filmpack.manifest/1"
MAX_MANIFEST = 1 << 20          # 1 MiB
MAX_PAYLOAD = 512 << 20         # 512 MiB
MIN_LUT = 2
MAX_LUT = 129

TABLE_KINDS = ("lut3d",)
DTYPES = ("float16le",)
LAYOUTS = ("rgb_r_fastest",)
INTERPOLATIONS = ("tetrahedral", "trilinear")
VALUE_ENCODINGS = ("linear", "log2")
SHAPERS = ("davinci_intermediate",)
COMPRESSIONS = ("none", "zlib")

_ID = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
_HEX64 = re.compile(r"^[0-9a-f]{64}$")

# Error codes, identical names on the Kotlin side (FilmPackError.Kind).
NOT_A_PACK = "NOT_A_PACK"
UNSUPPORTED_VERSION = "UNSUPPORTED_VERSION"
TRUNCATED = "TRUNCATED"
CORRUPT = "CORRUPT"
BAD_MANIFEST = "BAD_MANIFEST"
UNSUPPORTED_CONTENT = "UNSUPPORTED_CONTENT"
TOO_LARGE = "TOO_LARGE"


class PackError(Exception):
    def __init__(self, code: str, detail: str):
        super().__init__(f"{code}: {detail}")
        self.code = code
        self.detail = detail


@dataclass
class Pack:
    major: int
    minor: int
    manifest: dict
    tables: dict = field(default_factory=dict)  # id -> raw (uncompressed) bytes


def canonical_json(obj) -> bytes:
    """Sorted keys, no whitespace, UTF-8, no NaN — what both writers emit."""
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False,
                      allow_nan=False).encode("utf-8")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def lut_raw_length(size: int, channels: int = 3) -> int:
    return size * size * size * channels * 2


# ---- writing --------------------------------------------------------------

def write_pack(manifest: dict, tables: list[tuple[dict, bytes]], compression: str = "none") -> bytes:
    """manifest without 'tables'; tables = [(descriptor without offsets/hashes, raw bytes)]."""
    if compression not in COMPRESSIONS:
        raise ValueError(f"unknown compression {compression!r}")
    m = json.loads(json.dumps(manifest))  # deep copy, JSON-only values
    descs, payload, offset = [], bytearray(), 0
    for desc, raw in tables:
        stored = zlib.compress(raw, 9) if compression == "zlib" else raw
        d = dict(desc)
        d.update(offset=offset, stored_length=len(stored), raw_length=len(raw),
                 compression=compression, sha256=sha256_hex(raw))
        descs.append(d)
        payload += stored
        offset += len(stored)
    m["tables"] = descs
    validate_manifest(m)  # never write what we would refuse to read
    mbytes = canonical_json(m)
    head = MAGIC + struct.pack("<HHIQQ", FORMAT_MAJOR, FORMAT_MINOR, len(mbytes), len(payload), 0)
    body = head + mbytes + bytes(payload)
    return body + hashlib.sha256(body).digest()


# ---- reading --------------------------------------------------------------

def read_header(data: bytes) -> tuple[int, int, int, int]:
    """(major, minor, manifest_length, payload_length); raises PackError."""
    if data[:len(MAGIC)] != MAGIC[:min(len(data), len(MAGIC))]:
        raise PackError(NOT_A_PACK, "magic bytes do not match")
    if len(data) < HEADER_SIZE:
        raise PackError(TRUNCATED, f"{len(data)} bytes, header needs {HEADER_SIZE}")
    major, minor, mlen, plen, reserved = struct.unpack_from("<HHIQQ", data, len(MAGIC))
    if major != FORMAT_MAJOR:
        raise PackError(UNSUPPORTED_VERSION, f"format {major}.{minor}, this reader supports {FORMAT_MAJOR}.x")
    if reserved != 0:
        raise PackError(CORRUPT, "reserved header field is not zero")
    if mlen > MAX_MANIFEST or plen > MAX_PAYLOAD:
        raise PackError(TOO_LARGE, f"manifest {mlen} / payload {plen} bytes over the limit")
    return major, minor, mlen, plen


def read_pack(data: bytes) -> Pack:
    major, minor, mlen, plen = read_header(data)
    total = HEADER_SIZE + mlen + plen + TRAILER_SIZE
    if len(data) < total:
        raise PackError(TRUNCATED, f"{len(data)} bytes, header promises {total}")
    if len(data) > total:
        raise PackError(CORRUPT, f"{len(data) - total} trailing bytes after the hash")
    body_end = total - TRAILER_SIZE
    if hashlib.sha256(data[:body_end]).digest() != data[body_end:]:
        raise PackError(CORRUPT, "SHA-256 trailer does not match the content")
    try:
        manifest = json.loads(data[HEADER_SIZE:HEADER_SIZE + mlen].decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        raise PackError(BAD_MANIFEST, f"manifest is not UTF-8 JSON ({exc})") from None
    validate_manifest(manifest, payload_length=plen)
    payload = data[HEADER_SIZE + mlen:body_end]
    tables = {}
    for d in manifest["tables"]:
        stored = payload[d["offset"]:d["offset"] + d["stored_length"]]
        if d["compression"] == "zlib":
            try:
                raw = zlib.decompress(stored)
            except zlib.error as exc:
                raise PackError(CORRUPT, f"table {d['id']}: zlib ({exc})") from None
        else:
            raw = stored
        if len(raw) != d["raw_length"]:
            raise PackError(CORRUPT, f"table {d['id']}: {len(raw)} bytes, manifest says {d['raw_length']}")
        if sha256_hex(raw) != d["sha256"]:
            raise PackError(CORRUPT, f"table {d['id']}: SHA-256 mismatch")
        tables[d["id"]] = raw
    return Pack(major, minor, manifest, tables)


def _need(cond: bool, detail: str, code: str = BAD_MANIFEST) -> None:
    if not cond:
        raise PackError(code, detail)


def _is_int(v) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _str(v, max_len: int = 4096) -> bool:
    return isinstance(v, str) and 0 < len(v) <= max_len


def validate_manifest(m, payload_length: int | None = None) -> None:
    """The v1 manifest rules (docs/FILM_PACK_FORMAT.md 'Manifest')."""
    _need(isinstance(m, dict), "manifest is not a JSON object")
    schema = m.get("schema")
    _need(isinstance(schema, str), "missing schema")
    if schema != SCHEMA:
        code = UNSUPPORTED_CONTENT if schema.startswith("ritimcraw.filmpack.manifest/") else BAD_MANIFEST
        raise PackError(code, f"schema {schema!r}, expected {SCHEMA!r}")
    pack = m.get("pack")
    _need(isinstance(pack, dict), "missing pack object")
    _need(isinstance(pack.get("id"), str) and bool(_ID.match(pack["id"])), "pack.id must match [a-z0-9][a-z0-9._-]{0,63}")
    _need(_str(pack.get("version"), 32), "pack.version must be a non-empty string (<= 32)")
    src = m.get("source")
    _need(isinstance(src, dict) and _str(src.get("url")) and _str(src.get("commit"), 64), "source.url/commit required")
    lic = m.get("licenses")
    _need(isinstance(lic, list), "licenses must be a list")
    for x in lic:
        _need(isinstance(x, dict) and _str(x.get("name"), 200), "license.name required")
        _need(isinstance(x.get("sha256"), str) and bool(_HEX64.match(x["sha256"])), "license.sha256 must be 64 lower-case hex")

    tables = m.get("tables")
    _need(isinstance(tables, list) and tables, "tables must be a non-empty list")
    ids, expect_offset = set(), 0
    for t in tables:
        _need(isinstance(t, dict), "table entry is not an object")
        tid = t.get("id")
        _need(_str(tid, 64) and tid not in ids, f"table id {tid!r} missing or duplicated")
        ids.add(tid)
        for key, allowed in (("kind", TABLE_KINDS), ("dtype", DTYPES), ("layout", LAYOUTS),
                             ("interpolation", INTERPOLATIONS), ("value_encoding", VALUE_ENCODINGS),
                             ("compression", COMPRESSIONS)):
            v = t.get(key)
            _need(isinstance(v, str), f"table {tid}: {key} missing")
            _need(v in allowed, f"table {tid}: unsupported {key} {v!r}", UNSUPPORTED_CONTENT)
        shaper = t.get("shaper")
        _need(isinstance(shaper, dict) and isinstance(shaper.get("kind"), str), f"table {tid}: shaper.kind missing")
        _need(shaper["kind"] in SHAPERS, f"table {tid}: unsupported shaper {shaper['kind']!r}", UNSUPPORTED_CONTENT)
        for key in ("size", "channels", "offset", "stored_length", "raw_length"):
            _need(_is_int(t.get(key)) and t[key] >= 0, f"table {tid}: {key} must be a non-negative integer")
        _need(MIN_LUT <= t["size"] <= MAX_LUT, f"table {tid}: size {t['size']} outside {MIN_LUT}..{MAX_LUT}", UNSUPPORTED_CONTENT)
        _need(t["channels"] == 3, f"table {tid}: channels must be 3", UNSUPPORTED_CONTENT)
        _need(t["raw_length"] == lut_raw_length(t["size"], t["channels"]),
              f"table {tid}: raw_length {t['raw_length']} != size^3*channels*2")
        if t["compression"] == "none":
            _need(t["stored_length"] == t["raw_length"], f"table {tid}: uncompressed stored_length != raw_length")
        _need(t["offset"] == expect_offset, f"table {tid}: offset {t['offset']}, expected {expect_offset} (contiguous)")
        expect_offset += t["stored_length"]
        _need(isinstance(t.get("sha256"), str) and bool(_HEX64.match(t["sha256"])), f"table {tid}: sha256 must be 64 lower-case hex")
    if payload_length is not None:
        _need(expect_offset == payload_length, f"tables cover {expect_offset} bytes, payload is {payload_length}")

    pairs = m.get("pairs")
    _need(isinstance(pairs, list) and pairs, "pairs must be a non-empty list")
    codes = set()
    for p in pairs:
        _need(isinstance(p, dict), "pair entry is not an object")
        code = p.get("code")
        _need(_str(code, 32) and code not in codes, f"pair code {code!r} missing or duplicated")
        codes.add(code)
        _need(p.get("table") in ids, f"pair {code}: table {p.get('table')!r} not in tables")
        dn = p.get("display_name")
        _need(isinstance(dn, dict) and dn and all(isinstance(k, str) and _str(v, 200) for k, v in dn.items()),
              f"pair {code}: display_name must be a non-empty {{locale: name}} object")
        for side in ("input", "output"):
            s = p.get(side)
            _need(isinstance(s, dict) and _str(s.get("space"), 200) and _str(s.get("encoding"), 200),
                  f"pair {code}: {side}.space/encoding required")


# ---- shared test vector ---------------------------------------------------

VECTOR_HEADER = """\
# Ritimcraw film pack format v1 — shared test vector (SYNTHETIC values, not film data).
# Python (tools/film-ref/filmref/filmpack.py) and Kotlin (app FilmPackWriter test support)
# must both build `pack` byte-for-byte from `manifest_base` + `table.*` (compression none),
# and both readers must decode `pack` and `pack_zlib` to the same tables.
# `sample.*` = DWG linear input -> expected output (shaper + interpolation + value decode).
# Regenerate (only when the format changes): python3 tools/film-ref/pack.py vector --write
"""

VECTOR_TABLE_LIN = [  # 2^3 nodes, red fastest; exact float16 values incl. subnormal/max/neg-zero
    [0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [1.0, 1.0, 0.0],
    [0.0, 0.0, 1.0], [0.5, -2.0, 65504.0], [2.0 ** -24, 0.333251953125, -0.0], [1.0, 1.0, 1.0],
]
VECTOR_TABLE_LOG = [  # log2-encoded: decodes to 1/1024 .. 1
    [-10.0, -10.0, -10.0], [-1.0, -9.0, -9.5], [-9.0, -1.0, -9.25], [-0.5, -0.75, -8.0],
    [-9.5, -9.25, -1.0], [-0.25, -8.0, -0.5], [-8.0, -0.5, -0.25], [0.0, 0.0, 0.0],
]
VECTOR_SAMPLE_INPUTS = [
    ("lin", [0.18, 0.18, 0.18]),
    ("lin", [0.0, 0.05, 2.5]),
    ("log", [0.18, 0.18, 0.18]),
    ("log", [1.0, 0.01, 0.2]),
    ("log", [-0.5, 200.0, 0.02]),
]


def vector_manifest_base() -> dict:
    tdesc = {"kind": "lut3d", "size": 2, "channels": 3, "dtype": "float16le", "layout": "rgb_r_fastest",
             "interpolation": "tetrahedral", "shaper": {"kind": "davinci_intermediate", "domain": [0, 1],
                                                       "clamp": "edge"}}
    io = {"input": {"space": "DaVinci Wide Gamut", "white": "D65", "encoding": "scene-linear"},
          "output": {"space": "DaVinci Wide Gamut", "encoding": "linear", "referred": "display"}}
    return {
        "schema": SCHEMA,
        "pack": {"id": "ritimcraw.test.vector", "version": "1", "created": "2026-12-02T00:00:00Z",
                 "generator": "ritimcraw filmpack test vector"},
        "source": {"url": "synthetic:test-vector", "commit": "0" * 40, "version": "0"},
        "licenses": [{"name": "synthetic (no licence)", "sha256": "0" * 64}],
        "pairs": [
            {"code": "VT-LIN", "display_name": {"en": "Vector linear", "tr": "Vektör doğrusal"},
             "table": "VT-LIN.lut3d", **io},
            {"code": "VT-LOG", "display_name": {"en": "Vector log2"}, "table": "VT-LOG.lut3d", **io},
        ],
        "_tables": [dict(tdesc, id="VT-LIN.lut3d", value_encoding="linear"),
                    dict(tdesc, id="VT-LOG.lut3d", value_encoding="log2")],
    }


def vector_pack(compression: str = "none") -> bytes:
    from . import lut3d
    base = vector_manifest_base()
    descs = base.pop("_tables")
    raws = [lut3d.to_half_bytes(VECTOR_TABLE_LIN), lut3d.to_half_bytes(VECTOR_TABLE_LOG)]
    return write_pack(base, list(zip(descs, raws)), compression)


def vector_samples() -> list[tuple[str, list[float], list[float]]]:
    from . import lut3d
    out = []
    tabs = {"lin": (VECTOR_TABLE_LIN, "linear"), "log": (VECTOR_TABLE_LOG, "log2")}
    for which, x in VECTOR_SAMPLE_INPUTS:
        tab, enc = tabs[which]
        y = lut3d.apply(lut3d.quantize_half(tab), 2, [x], interpolation="tetrahedral", value_encoding=enc)[0]
        out.append((which, x, y))
    return out


def vector_text() -> str:
    base = vector_manifest_base()
    descs = base.pop("_tables")
    lines = [VECTOR_HEADER.rstrip("\n")]
    lines.append("manifest_base=" + canonical_json(base).decode("utf-8"))
    from . import lut3d
    for d, tab in zip(descs, (VECTOR_TABLE_LIN, VECTOR_TABLE_LOG)):
        lines.append(f"table_desc.{d['id']}=" + canonical_json(d).decode("utf-8"))
        lines.append(f"table.{d['id']}=" + lut3d.to_half_bytes(tab).hex())
    for i, (which, x, y) in enumerate(vector_samples()):
        lines.append(f"sample.{i}={which}:" + ",".join(repr(float(v)) for v in x) + "->"
                     + ",".join(repr(float(v)) for v in y))
    packed = vector_pack("none")
    lines.append("pack=" + packed.hex())
    lines.append("pack_sha256=" + sha256_hex(packed))
    lines.append("pack_zlib=" + vector_pack("zlib").hex())
    return "\n".join(lines) + "\n"


def parse_vector(text: str) -> dict:
    out = {}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        k, _, v = line.partition("=")
        out[k] = v
    return out

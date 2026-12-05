"""Film pack format v1: write/read, integrity, rejection of damaged packs, the
shared test vector, the pack CLI on synthetic tables, and (only when the local
reference exists) the real table tier.  WP 6.2.  No film data in here."""

import hashlib
import io
import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

from filmref import filmpack as fp
from filmref import lut3d, paths

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import pack as pack_cli  # noqa: E402


def synthetic_table(n=5):
    """A smooth synthetic 'film' (NOT film data): 5^3, log2 values."""
    rows = []
    for (r, g, b) in lut3d.grid_codes(n):
        y = [0.02 + 0.7 * r * (0.8 + 0.2 * g), 0.03 + 0.6 * g, 0.01 + 0.5 * b * b]
        rows.append([lut3d.encode_value("log2", v) for v in y])
    return lut3d.to_half_bytes(rows)


def synthetic_manifest(n_pairs=2):
    io_ = {"input": {"space": "DaVinci Wide Gamut", "white": "D65", "encoding": "scene-linear"},
           "output": {"space": "DaVinci Wide Gamut", "encoding": "linear", "referred": "display"}}
    return {
        "schema": fp.SCHEMA,
        "pack": {"id": "ritimcraw.test.synthetic", "version": "3"},
        "source": {"url": "synthetic:unit-test", "commit": "f" * 40},
        "licenses": [{"name": "synthetic", "sha256": "a" * 64, "applies_to": "data"}],
        "pairs": [{"code": f"SY-{i}", "display_name": {"en": f"Synthetic {i}", "tr": f"Sentetik {i}"},
                   "table": f"SY-{i}.lut3d", **io_} for i in range(n_pairs)],
    }


def synthetic_tables(n_pairs=2, n=5):
    desc = {"kind": "lut3d", "size": n, "channels": 3, "dtype": "float16le", "layout": "rgb_r_fastest",
            "interpolation": "tetrahedral", "value_encoding": "log2",
            "shaper": {"kind": "davinci_intermediate", "domain": [0, 1], "clamp": "edge"}}
    return [(dict(desc, id=f"SY-{i}.lut3d"), synthetic_table(n)) for i in range(n_pairs)]


def synthetic_pack(compression="none"):
    return fp.write_pack(synthetic_manifest(), synthetic_tables(), compression)


def reseal(data: bytes) -> bytes:
    """Recompute the trailer so a deliberate edit is caught by the deeper checks."""
    body = data[:-32]
    return body + hashlib.sha256(body).digest()


def with_manifest(data: bytes, edit) -> bytes:
    """Rewrite the manifest JSON (edit(dict) -> dict) keeping the frame consistent."""
    mlen = struct.unpack_from("<I", data, 12)[0]
    m = json.loads(data[32:32 + mlen])
    mb = fp.canonical_json(edit(m))
    head = bytearray(data[:32])
    struct.pack_into("<I", head, 12, len(mb))
    body = bytes(head) + mb + data[32 + mlen:-32]
    return body + hashlib.sha256(body).digest()


class FormatTest(unittest.TestCase):
    def assertPackError(self, code, data):
        with self.assertRaises(fp.PackError) as cm:
            fp.read_pack(data)
        self.assertEqual(cm.exception.code, code, cm.exception.detail)

    def test_round_trip_plain_and_zlib(self):
        for comp in ("none", "zlib"):
            data = synthetic_pack(comp)
            self.assertEqual(data[:8], fp.MAGIC)
            pack = fp.read_pack(data)
            self.assertEqual((pack.major, pack.minor), (1, 0))
            self.assertEqual(pack.manifest["pack"]["id"], "ritimcraw.test.synthetic")
            self.assertEqual(set(pack.tables), {"SY-0.lut3d", "SY-1.lut3d"})
            self.assertEqual(pack.tables["SY-0.lut3d"], synthetic_table())
            t = pack.manifest["tables"][1]
            self.assertEqual(t["offset"], pack.manifest["tables"][0]["stored_length"])
            self.assertEqual(t["compression"], comp)
            self.assertEqual(t["raw_length"], 5 ** 3 * 3 * 2)
            self.assertEqual(pack.manifest["pairs"][0]["display_name"]["tr"], "Sentetik 0")

    def test_header_fields(self):
        data = synthetic_pack()
        major, minor, mlen, plen, res = struct.unpack_from("<HHIQQ", data, 8)
        self.assertEqual((major, minor, res), (1, 0, 0))
        self.assertEqual(len(data), 32 + mlen + plen + 32)
        self.assertEqual(data[-32:], hashlib.sha256(data[:-32]).digest())

    def test_writer_is_deterministic_and_canonical(self):
        a, b = synthetic_pack(), synthetic_pack()
        self.assertEqual(a, b)
        mlen = struct.unpack_from("<I", a, 12)[0]
        text = a[32:32 + mlen].decode()
        self.assertNotIn(" ", text.replace("Synthetic 0", "").replace("Synthetic 1", "")
                         .replace("Sentetik 0", "").replace("Sentetik 1", "").replace("DaVinci Wide Gamut", ""))
        self.assertEqual(fp.canonical_json(json.loads(text)).decode(), text)

    def test_bad_magic(self):
        data = bytearray(synthetic_pack())
        data[1] = ord("X")
        self.assertPackError(fp.NOT_A_PACK, bytes(data))
        self.assertPackError(fp.NOT_A_PACK, b"PK\x03\x04 a zip file")
        self.assertPackError(fp.NOT_A_PACK, b"{\"json\": true}")

    def test_empty_file_is_truncated_not_crash(self):
        self.assertPackError(fp.TRUNCATED, b"")
        self.assertPackError(fp.TRUNCATED, fp.MAGIC[:5])

    def test_future_and_zero_major_version(self):
        data = bytearray(synthetic_pack())
        struct.pack_into("<H", data, 8, 2)
        self.assertPackError(fp.UNSUPPORTED_VERSION, bytes(data))
        struct.pack_into("<H", data, 8, 0)
        self.assertPackError(fp.UNSUPPORTED_VERSION, bytes(data))

    def test_newer_minor_is_read(self):
        data = bytearray(synthetic_pack())
        struct.pack_into("<H", data, 10, 7)
        pack = fp.read_pack(reseal(bytes(data)))
        self.assertEqual(pack.minor, 7)

    def test_truncated_anywhere(self):
        data = synthetic_pack()
        for cut in (8, 31, 32, 40, len(data) // 2, len(data) - 33, len(data) - 1):
            self.assertPackError(fp.TRUNCATED, data[:cut])

    def test_trailing_garbage(self):
        self.assertPackError(fp.CORRUPT, synthetic_pack() + b"\x00")

    def test_flipped_bit_anywhere_is_corrupt(self):
        data = synthetic_pack()
        mlen = struct.unpack_from("<I", data, 12)[0]
        for pos in (32 + 3, 32 + mlen + 10, len(data) - 40, len(data) - 1):
            bad = bytearray(data)
            bad[pos] ^= 0x01
            self.assertPackError(fp.CORRUPT, bytes(bad))

    def test_table_hash_checked_even_with_a_valid_trailer(self):
        data = bytearray(synthetic_pack())
        mlen = struct.unpack_from("<I", data, 12)[0]
        data[32 + mlen + 4] ^= 0x40
        self.assertPackError(fp.CORRUPT, reseal(bytes(data)))

    def test_bad_zlib_stream(self):
        data = bytearray(synthetic_pack("zlib"))
        mlen = struct.unpack_from("<I", data, 12)[0]
        data[32 + mlen + 2] ^= 0xFF
        self.assertPackError(fp.CORRUPT, reseal(bytes(data)))

    def test_reserved_and_size_limits(self):
        data = bytearray(synthetic_pack())
        struct.pack_into("<Q", data, 24, 1)
        self.assertPackError(fp.CORRUPT, bytes(data))
        data = bytearray(synthetic_pack())
        struct.pack_into("<I", data, 12, fp.MAX_MANIFEST + 1)
        self.assertPackError(fp.TOO_LARGE, bytes(data))
        data = bytearray(synthetic_pack())
        struct.pack_into("<Q", data, 16, 1 << 40)
        self.assertPackError(fp.TOO_LARGE, bytes(data))

    def test_manifest_not_json(self):
        data = synthetic_pack()
        mlen = struct.unpack_from("<I", data, 12)[0]
        bad = bytearray(data)
        bad[32] = ord("[")  # '{' -> '[' : still same length, not an object / broken JSON
        self.assertPackError(fp.BAD_MANIFEST, reseal(bytes(bad)))
        bad = bytearray(data)
        bad[32 + 5] = 0xFF  # invalid UTF-8
        self.assertPackError(fp.BAD_MANIFEST, reseal(bytes(bad)))
        self.assertGreater(mlen, 10)

    def test_manifest_rules(self):
        data = synthetic_pack()

        def edit_table(key, value):
            def f(m):
                m["tables"][0][key] = value
                return m
            return f

        cases = [
            (fp.UNSUPPORTED_CONTENT, edit_table("dtype", "float32le")),
            (fp.UNSUPPORTED_CONTENT, edit_table("interpolation", "cubic")),
            (fp.UNSUPPORTED_CONTENT, edit_table("value_encoding", "gamma")),
            (fp.UNSUPPORTED_CONTENT, edit_table("shaper", {"kind": "log_c"})),
            (fp.UNSUPPORTED_CONTENT, edit_table("size", 1)),
            (fp.UNSUPPORTED_CONTENT, edit_table("size", 200)),
            (fp.BAD_MANIFEST, edit_table("size", 6)),        # raw_length no longer size^3*3*2
            (fp.BAD_MANIFEST, edit_table("offset", 2)),      # not contiguous
            (fp.BAD_MANIFEST, edit_table("sha256", "XYZ")),
            (fp.BAD_MANIFEST, edit_table("size", True)),
            (fp.UNSUPPORTED_CONTENT, lambda m: {**m, "schema": "ritimcraw.filmpack.manifest/2"}),
            (fp.BAD_MANIFEST, lambda m: {**m, "schema": "something/1"}),
            (fp.BAD_MANIFEST, lambda m: {**m, "pack": {"id": "Bad Id!", "version": "1"}}),
            (fp.BAD_MANIFEST, lambda m: {**m, "pairs": []}),
            (fp.BAD_MANIFEST, lambda m: {**m, "pairs": [dict(m["pairs"][0], table="nope")]}),
            (fp.BAD_MANIFEST, lambda m: {**m, "pairs": [m["pairs"][0], m["pairs"][0]]}),
            (fp.BAD_MANIFEST, lambda m: {**m, "pairs": [dict(m["pairs"][0], display_name={})]}),
            (fp.BAD_MANIFEST, lambda m: {k: v for k, v in m.items() if k != "source"}),
            (fp.BAD_MANIFEST, lambda m: {**m, "licenses": [{"name": "x", "sha256": "1234"}]}),
        ]
        for code, edit in cases:
            self.assertPackError(code, with_manifest(data, edit))

    def test_writer_refuses_invalid_content(self):
        with self.assertRaises(fp.PackError):
            fp.write_pack({**synthetic_manifest(), "schema": "x/1"}, synthetic_tables())
        with self.assertRaises(ValueError):
            fp.write_pack(synthetic_manifest(), synthetic_tables(), "lzma")


class VectorTest(unittest.TestCase):
    """The shared vector locks the byte format for both languages."""

    def setUp(self):
        self.vec = fp.parse_vector(pack_cli.VECTOR_PATH.read_text())

    def test_vector_file_is_what_the_writer_produces(self):
        self.assertEqual(pack_cli.VECTOR_PATH.read_text(), fp.vector_text(),
                         "format changed? regenerate with: python3 tools/film-ref/pack.py vector --write")

    def test_vector_rebuilt_from_its_own_inputs(self):
        base = json.loads(self.vec["manifest_base"])
        tables = []
        for tid in ("VT-LIN.lut3d", "VT-LOG.lut3d"):
            tables.append((json.loads(self.vec[f"table_desc.{tid}"]), bytes.fromhex(self.vec[f"table.{tid}"])))
        data = fp.write_pack(base, tables, "none")
        self.assertEqual(data.hex(), self.vec["pack"])
        self.assertEqual(fp.sha256_hex(data), self.vec["pack_sha256"])

    def test_both_vector_packs_decode_to_the_tables(self):
        for key in ("pack", "pack_zlib"):
            pack = fp.read_pack(bytes.fromhex(self.vec[key]))
            for tid in ("VT-LIN.lut3d", "VT-LOG.lut3d"):
                self.assertEqual(pack.tables[tid].hex(), self.vec[f"table.{tid}"])
        self.assertEqual(lut3d.from_half_bytes(bytes.fromhex(self.vec["table.VT-LIN.lut3d"]))[6][0], 2.0 ** -24)

    def test_vector_samples(self):
        for i, (which, x, y) in enumerate(fp.vector_samples()):
            line = self.vec[f"sample.{i}"]
            self.assertTrue(line.startswith(which + ":"))
            xs, ys = line.split(":", 1)[1].split("->")
            self.assertEqual([float(v) for v in xs.split(",")], x)
            for a, b in zip((float(v) for v in ys.split(",")), y):
                self.assertEqual(a, b)

    def test_vector_is_small_and_synthetic(self):
        text = pack_cli.VECTOR_PATH.read_text()
        self.assertLess(len(text), 16 * 1024)
        self.assertIn("synthetic:test-vector", text)


class CliTest(unittest.TestCase):
    def run_cli(self, *argv):
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = pack_cli.main(list(argv))
        return rc, buf.getvalue()

    def make_tables_home(self, root: Path, passing=True):
        tdir = root / "tables"
        tdir.mkdir(parents=True)
        index = {"schema": "ritimcraw.filmref.tables/1",
                 "reference": {"source_url": "synthetic:unit-test", "commit": "e" * 40, "version": "0",
                               "license": {"code": "Code licence", "data": "Data licence",
                                           "files": {"LICENSE": "1" * 64, "DATA_LICENSE.txt": "2" * 64}}},
                 "pairs": {}}
        for code in ("FR-A", "FR-B", "FR-C", "FR-D"):
            raw = synthetic_table()
            (tdir / f"{code}.lut3d.f16").write_bytes(raw)
            index["pairs"][code] = {
                "code": code, "negative": "neg", "print": "prn", "negative_sha256": "3" * 64,
                "print_sha256": "4" * 64, "file": f"{code}.lut3d.f16", "sha256": hashlib.sha256(raw).hexdigest(),
                "descriptor": dict(synthetic_tables(1)[0][0], id=f"{code}.lut3d"),
                "validation": {"tier": "table", "pass": passing, "de2000_mean": 0.1, "de2000_max": 0.3}}
        (tdir / "index.json").write_text(json.dumps(index))

    def test_build_inspect_verify_on_synthetic_tables(self):
        with tempfile.TemporaryDirectory() as d:
            home = Path(d)
            self.make_tables_home(home)
            rc, out = self.run_cli("--home", str(home), "build", "--zlib")
            self.assertEqual(rc, 0, out)
            pack_path = home / "packs" / "ritimcraw.film.core-1.rfp"
            pack = fp.read_pack(pack_path.read_bytes())
            self.assertEqual([p["code"] for p in pack.manifest["pairs"]], ["FR-A", "FR-B", "FR-C", "FR-D"])
            lic = {x["applies_to"]: x for x in pack.manifest["licenses"]}
            self.assertEqual(lic["data"]["name"], "Data licence")
            self.assertEqual(lic["code"]["sha256"], "1" * 64)
            self.assertEqual(pack.manifest["source"]["commit"], "e" * 40)
            self.assertEqual(pack.manifest["pairs"][0]["output"]["referred"], "display")
            rc, out = self.run_cli("inspect", str(pack_path))
            self.assertEqual(rc, 0, out)
            self.assertIn("5^3 tetrahedral log2", out)
            rc, out = self.run_cli("--home", str(home), "verify", str(pack_path))
            self.assertEqual(rc, 0, out)
            self.assertIn("integrity only", out)
            pack_path.write_bytes(pack_path.read_bytes()[:-1])
            rc, out = self.run_cli("inspect", str(pack_path))
            self.assertEqual(rc, 1)
            self.assertIn("TRUNCATED", out)

    def test_build_refuses_failed_tables_and_repo_output(self):
        with tempfile.TemporaryDirectory() as d:
            home = Path(d)
            self.make_tables_home(home, passing=False)
            rc, out = self.run_cli("--home", str(home), "build")
            self.assertEqual(rc, 1)
            self.assertIn("did not pass", out)
        with tempfile.TemporaryDirectory() as d:
            home = Path(d)
            self.make_tables_home(home)
            with self.assertRaises(SystemExit):
                self.run_cli("--home", str(home), "build", "--out", str(paths.REPO_ROOT / "x.rfp"))
            self.assertFalse((paths.REPO_ROOT / "x.rfp").exists())


def local_reference_ready() -> bool:
    h = paths.home()
    return (paths.manifest_path(h).exists() and paths.golden_dir(h).is_dir() and paths.venv_python(h).exists()
            and os.environ.get("RITIMCRAW_FILMREF_SKIP", "0") != "1")


@unittest.skipUnless(local_reference_ready(), "no local film reference on this machine")
class RealTableTierTest(unittest.TestCase):
    """Bakes every pair at the shipped settings into a temp dir and requires the table tier."""

    def test_tables_pass_the_table_tier(self):
        with tempfile.TemporaryDirectory() as d:
            res = subprocess.run([sys.executable, str(TOOLS / "build_tables.py"), "--out", d, "--holdout", "0"],
                                 capture_output=True, text=True, timeout=600)
            self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
            index = json.loads((Path(d) / "index.json").read_text())
            # (2026-12-05) the pair list is pairs.json's own — 26 pairs, the
            # per-pair size from its "size" field (49 default, 57/65/81 where
            # the table tier needed more).
            expected = {p["code"]: p.get("size", 49) for p in json.loads((TOOLS / "pairs.json").read_text())["pairs"]}
            self.assertEqual(sorted(index["pairs"]), sorted(expected))
            for code, e in index["pairs"].items():
                v = e["validation"]
                self.assertTrue(v["pass"], code)
                self.assertLessEqual(v["de2000_max"], 1.0)
                self.assertLessEqual(v["de2000_mean"], 0.35)
                self.assertEqual(e["descriptor"]["size"], expected[code])
            data = fp.write_pack({"schema": fp.SCHEMA, "pack": {"id": "ritimcraw.test.real", "version": "0"},
                                  "source": {"url": "local", "commit": "0" * 40}, "licenses": [],
                                  "pairs": [{"code": c, "display_name": {"en": c}, "table": e["descriptor"]["id"],
                                             "input": {"space": "x", "encoding": "y"},
                                             "output": {"space": "x", "encoding": "y"}}
                                            for c, e in index["pairs"].items()]},
                                 [(e["descriptor"], (Path(d) / e["file"]).read_bytes())
                                  for e in index["pairs"].values()])
            self.assertEqual(len(fp.read_pack(data).tables), len(expected))


if __name__ == "__main__":
    unittest.main()

import json
import tempfile
import unittest
from pathlib import Path

from filmref import golden as gd
from filmref import manifest as mf
from filmref import paths
from filmref import source

TOOLS = Path(__file__).resolve().parents[1]


class GoldenFileTest(unittest.TestCase):
    def test_roundtrip_is_float32_little_endian(self):
        rows = [[0.1, 0.2, 0.3], [1.5, -0.25, 46.08]]
        data = gd.pack_rows(rows)
        self.assertEqual(len(data), 24)
        self.assertEqual(data[:4], bytes.fromhex("cdcccc3d"))  # 0.1f LE
        back = gd.unpack_rows(data)
        for r, b in zip(rows, back):
            for x, y in zip(r, b):
                self.assertAlmostEqual(x, y, delta=abs(x) * 1e-7)

    def test_bad_size_rejected(self):
        with self.assertRaises(ValueError):
            gd.unpack_rows(b"\0" * 10)

    def test_read_accepts_pair_dir(self):
        with tempfile.TemporaryDirectory() as t:
            gd.write_rows(Path(t) / gd.OUTPUT_NAME, [[1, 2, 3]])
            self.assertEqual(gd.read_rows(Path(t)), [[1.0, 2.0, 3.0]])


class ManifestTest(unittest.TestCase):
    def test_example_manifest_validates(self):
        example = json.loads((TOOLS / "manifest.example.json").read_text())
        self.assertEqual(mf.validate(example), [])

    def test_validator_catches_errors(self):
        example = json.loads((TOOLS / "manifest.example.json").read_text())
        example["reference"]["commit"] = "abc"
        del example["reference"]["license"]
        example["golden"]["FR-A"]["channels"] = 4
        example["pairs"]["bad name"] = example["pairs"]["FR-A"]
        errors = "\n".join(mf.validate(example))
        self.assertIn("$.reference.commit", errors)
        self.assertIn("missing 'license'", errors)
        self.assertIn("channels", errors)
        self.assertIn("'bad name'", errors)

    def test_write_is_validated_and_atomic(self):
        with tempfile.TemporaryDirectory() as t:
            p = Path(t) / "manifest.json"
            m = mf.empty()
            m["patch_set"] = {"sha256": "0" * 64, "count": 3}
            mf.write(p, m)
            self.assertEqual(mf.load(p)["patch_set"]["count"], 3)
            m["patch_set"]["count"] = 0
            with self.assertRaises(ValueError):
                mf.write(p, m)
            self.assertEqual(mf.load(p)["patch_set"]["count"], 3, "failed write must not clobber")
            self.assertEqual(sorted(x.name for x in Path(t).iterdir()), ["manifest.json"])

    def test_load_missing_gives_empty(self):
        with tempfile.TemporaryDirectory() as t:
            m = mf.load(Path(t) / "none.json")
            self.assertEqual(m["schema"], mf.SCHEMA_ID)


class SourceAndPathsTest(unittest.TestCase):
    def test_doc_carries_pinned_source(self):
        url, commit = source.pinned_source()
        self.assertTrue(url.startswith("https://"))
        self.assertRegex(commit, r"^[0-9a-f]{40}$")

    def test_parse_variants(self):
        url, c = source.parse_source("x\n- **Kaynak:** <https://example.org/a/b> · commit `" + "a" * 40 + "` (v1)\n")
        self.assertEqual((url, c), ("https://example.org/a/b", "a" * 40))
        with self.assertRaises(ValueError):
            source.parse_source("- **Kaynak:** https://example.org/a/b commit abc")

    def test_refuses_to_write_inside_repo(self):
        with self.assertRaises(SystemExit):
            paths.assert_outside_repo(paths.REPO_ROOT / "tools" / "film-ref" / "golden")
        paths.assert_outside_repo(Path(tempfile.gettempdir()) / "ritimcraw-filmref-test")

    def test_home_env_override(self):
        import os
        old = os.environ.get(paths.ENV_HOME)
        try:
            os.environ[paths.ENV_HOME] = "/tmp/x-filmref"
            self.assertEqual(paths.home(), Path("/tmp/x-filmref"))
            self.assertEqual(paths.manifest_path(), Path("/tmp/x-filmref/manifest.json"))
        finally:
            if old is None:
                os.environ.pop(paths.ENV_HOME, None)
            else:
                os.environ[paths.ENV_HOME] = old


if __name__ == "__main__":
    unittest.main()

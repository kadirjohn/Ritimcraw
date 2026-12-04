"""End-to-end toolchain test against a SYNTHETIC reference (no film data).

A throw-away git repository with a fake package stands in for the pinned
reference: setup.py clones/pins it, writes the manifest; generate.py (only
when numpy is importable, e.g. in the reference venv) produces goldens;
compare checks exact self-regeneration and catches a deliberate drift.
"""

import hashlib
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from contextlib import redirect_stdout
from pathlib import Path

from filmref import compare_core as cc
from filmref import golden as gd
from filmref import manifest as mf
from filmref import patches as pt

TOOLS = Path(__file__).resolve().parents[1]

FAKE_INIT = textwrap.dedent('''
    """Synthetic stand-in reference for Ritimcraw tool tests."""
    import os
    from dataclasses import dataclass, field
    import numpy as np

    @dataclass
    class Info:
        reference_illuminant: str = "D55"

    @dataclass
    class Profile:
        name: str
        info: Info = field(default_factory=Info)

    @dataclass
    class Toggle:
        active: bool = True

    @dataclass
    class FilmRender:
        grain: Toggle = field(default_factory=Toggle)
        halation: Toggle = field(default_factory=Toggle)
        dir_couplers: Toggle = field(default_factory=Toggle)

    @dataclass
    class Debug:
        lut_mode: bool = False
        deactivate_spatial_effects: bool = False
        deactivate_stochastic_effects: bool = False

    @dataclass
    class Camera:
        auto_exposure: bool = True
        exposure_compensation_ev: float = 0.0

    @dataclass
    class IO:
        input_color_space: str = "ProPhoto RGB"
        input_cctf_decoding: bool = False
        output_color_space: str = "sRGB"
        output_cctf_encoding: bool = True
        upscale_factor: float = 1.0
        crop: bool = False
        scan_film: bool = False

    @dataclass
    class Empty:
        pass

    @dataclass
    class Params:
        film: Profile
        print: Profile
        film_render: FilmRender = field(default_factory=FilmRender)
        debug: Debug = field(default_factory=Debug)
        camera: Camera = field(default_factory=Camera)
        io: IO = field(default_factory=IO)
        settings: Empty = field(default_factory=Empty)
        enlarger: Empty = field(default_factory=Empty)
        scanner: Empty = field(default_factory=Empty)

    def init_params(film_profile="neg_a", print_profile="print_a"):
        return Params(film=Profile(film_profile), print=Profile(print_profile))

    def digest_params(params):
        return params

    class Simulator:
        def __init__(self, params):
            p = params
            assert p.debug.lut_mode and not p.film_render.grain.active and not p.film_render.halation.active
            assert not p.camera.auto_exposure and not p.io.output_cctf_encoding
            assert p.io.input_color_space == p.io.output_color_space == "DaVinci Wide Gamut"
            self.k = 0.35 if p.print.name == "print_a" else 0.5
            if os.environ.get("FAKEREF_DRIFT") == "1":
                self.k *= 1.01

        def process(self, image):
            x = np.maximum(np.asarray(image, dtype=np.float64), 0.0)
            return 0.75 * x / (x + self.k)
''')


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def load_script(name):
    spec = importlib.util.spec_from_file_location(f"filmref_script_{name}", TOOLS / f"{name}.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def git(cwd, *args):
    return subprocess.run(["git", "-C", str(cwd), *args], check=True, capture_output=True, text=True).stdout.strip()


try:
    import numpy  # noqa: F401
    HAVE_NUMPY = True
except ImportError:
    HAVE_NUMPY = False


class SyntheticToolchainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="ritimcraw-filmref-test-")
        root = Path(cls.tmp.name)
        up = root / "upstream"
        (up / "src" / "fakeref" / "data" / "profiles").mkdir(parents=True)
        (up / "pyproject.toml").write_text(
            '[project]\nname = "fakeref"\nversion = "1.2.3"\nlicense = { text = "GPLv3" }\n')
        (up / "src" / "fakeref" / "__init__.py").write_text(FAKE_INIT)
        prof = up / "src" / "fakeref" / "data" / "profiles"
        (prof / "neg_a.json").write_text(json.dumps({"synthetic": "negative a"}))
        (prof / "print_a.json").write_text(json.dumps({"synthetic": "print a"}))
        (prof / "print_b.json").write_text(json.dumps({"synthetic": "print b"}))
        (up / "LICENSE").write_text("GNU GENERAL PUBLIC LICENSE Version 3 (synthetic)\n")
        (up / "DATA_LICENSE.txt").write_text("profiles: CC BY-SA 4.0 (synthetic)\n")
        git(up, "init", "-q")
        git(up, "add", "-A")
        git(up, "-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "synthetic")
        cls.commit = git(up, "rev-parse", "HEAD")
        cls.url = up.as_uri()
        cls.home = root / "home"
        cls.pairs_file = root / "pairs.json"
        cls.pairs_file.write_text(json.dumps({"pairs": [
            {"code": "FR-A", "negative_sha256": sha(prof / "neg_a.json"), "print_sha256": sha(prof / "print_a.json")},
            {"code": "FR-B", "negative_sha256": sha(prof / "neg_a.json"), "print_sha256": sha(prof / "print_b.json")},
        ]}))
        cls.setup_mod = load_script("setup")
        cls.run_setup()

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    @classmethod
    def run_setup(cls, *extra):
        with redirect_stdout(io.StringIO()):
            return cls.setup_mod.main(["--home", str(cls.home), "--source-url", cls.url, "--commit", cls.commit,
                                       "--skip-install", "--python", sys.executable, *extra])

    def manifest(self):
        return mf.load(self.home / "manifest.json")

    def test_setup_pins_commit_and_records_provenance(self):
        m = self.manifest()
        self.assertEqual(mf.validate(m), [])
        ref = m["reference"]
        self.assertEqual(ref["commit"], self.commit)
        self.assertEqual(git(self.home / "src", "rev-parse", "HEAD"), self.commit)
        self.assertEqual(ref["version"], "1.2.3")
        self.assertEqual(ref["python_package"], "fakeref")
        self.assertEqual(ref["license"]["code"], "GPLv3 (declared)")
        self.assertEqual(ref["license"]["data"], "CC BY-SA 4.0 (declared)")
        self.assertIn("src/src/fakeref/data/profiles/neg_a.json", m["data_files"])
        self.assertTrue((self.home / "venv" / "bin" / "python").exists())

    def test_setup_is_idempotent(self):
        before = self.manifest()["data_files"]
        self.assertEqual(self.run_setup(), 0)
        self.assertEqual(self.manifest()["data_files"], before)
        self.assertEqual(self.manifest()["reference"]["commit"], self.commit)

    def test_setup_refuses_dirty_clone(self):
        f = self.home / "src" / "LICENSE"
        original = f.read_text()
        f.write_text(original + "local edit\n")
        try:
            with self.assertRaises(SystemExit):
                self.run_setup()
        finally:
            f.write_text(original)

    @unittest.skipUnless(HAVE_NUMPY, "generate needs numpy (runs in the reference venv)")
    def test_generate_selfcheck_and_drift(self):
        gen = load_script("generate")
        common = ["--home", str(self.home), "--pairs-file", str(self.pairs_file), "--no-reexec"]
        with redirect_stdout(io.StringIO()):
            self.assertEqual(gen.main(common), 0)
        m = self.manifest()
        self.assertEqual(mf.validate(m), [])
        self.assertEqual(m["pairs"]["FR-A"]["negative"], "neg_a")
        self.assertEqual(m["pairs"]["FR-B"]["print"], "print_b")
        doc = pt.load()
        golden_a = self.home / "golden" / "FR-A"
        self.assertEqual(mf.sha256_file(golden_a / gd.OUTPUT_NAME), m["golden"]["FR-A"]["sha256"])
        self.assertEqual(m["golden"]["FR-A"]["rows"], doc["count"])
        self.assertEqual(m["patch_set"]["count"], doc["count"])
        self.assertTrue(m["golden"]["FR-A"]["params"]["debug"]["lut_mode"])
        self.assertFalse(m["golden"]["FR-A"]["params"]["film_render"]["grain_active"])
        meta = gd.read_meta(golden_a)
        self.assertEqual(meta["patch_ids"], [p["id"] for p in doc["patches"]])

        regen = Path(self.tmp.name) / "regen"
        with redirect_stdout(io.StringIO()):
            gen.main(common + ["--into", str(regen)])
        self.assertEqual(self.manifest()["golden"], m["golden"], "--into must not touch the manifest")
        exact = cc.tier_limits("exact")
        for code in ("FR-A", "FR-B"):
            rep = cc.compare(gd.read_rows(self.home / "golden" / code), gd.read_rows(regen / code),
                             doc["patches"], exact)
            self.assertTrue(rep["summary"]["pass"], code)
        a, b = gd.read_rows(golden_a), gd.read_rows(self.home / "golden" / "FR-B")
        self.assertNotEqual(a, b, "pairs must differ")

        drift = Path(self.tmp.name) / "drift"
        os.environ["FAKEREF_DRIFT"] = "1"
        try:
            with redirect_stdout(io.StringIO()):
                gen.main(common + ["--into", str(drift), "--pairs", "FR-A"])
        finally:
            os.environ.pop("FAKEREF_DRIFT")
        rep = cc.compare(gd.read_rows(golden_a), gd.read_rows(drift / "FR-A"), doc["patches"], exact)
        self.assertFalse(rep["summary"]["pass"])

        compare = load_script("compare")
        with redirect_stdout(io.StringIO()):
            self.assertEqual(compare.main(["--verify-manifest", "--home", str(self.home)]), 0)
        (golden_a / gd.OUTPUT_NAME).write_bytes(gd.pack_rows([[0, 0, 0]] * doc["count"]))
        with redirect_stdout(io.StringIO()):
            self.assertEqual(compare.main(["--verify-manifest", "--home", str(self.home)]), 1)


if __name__ == "__main__":
    unittest.main()

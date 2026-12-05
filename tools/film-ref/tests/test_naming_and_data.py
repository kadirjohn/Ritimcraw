"""D13 hygiene for the tool directory itself (the JVM guard covers the whole tree).

* The reference project is named only by its URL on the documented 'Kaynak'
  line of docs/FILM_REFERENCE.md: no tool file, the guard test, the gate or
  .gitignore carries its name or its owner's name.
* Stock names resolved into the LOCAL manifest (if one exists on this
  machine) appear nowhere in the repository's film files.
* tools/film-ref holds only tool/definition file types.
"""

import json
import re
import unittest
from pathlib import Path

from filmref import paths, source

REPO = paths.REPO_ROOT
TOOLS = paths.TOOLS_DIR
ALLOWED_SUFFIXES = {".py", ".sh", ".json", ".txt", ".md"}
ALLOWED_JSON = {"patches.json", "pairs.json", "contract.json", "manifest.schema.json", "manifest.example.json"}


def tool_files():
    return [p for p in TOOLS.rglob("*") if p.is_file() and "__pycache__" not in p.parts]


def checked_files():
    extra = [REPO / "tools" / "build-desktop.sh", REPO / ".gitignore", REPO / "docs" / "FILM_PACK_FORMAT.md"]
    extra += list((REPO / "app" / "src" / "test").rglob("FilmReference*Test.kt"))
    # WP 6.2 loader and its tests: no reference or stock names either.
    for src in ("main", "test"):
        extra += list((REPO / "app" / "src" / src / "java" / "com" / "ritim" / "ritimcraw" / "film").glob("*.kt"))
    return tool_files() + [p for p in extra if p.exists()]


class NamingTest(unittest.TestCase):
    def tokens(self):
        url, _ = source.pinned_source()
        parts = [p for p in re.split(r"[/:]", url) if p]
        # .../<owner>/<project>
        return {parts[-1].lower(), parts[-2].lower()}

    def test_reference_named_only_on_source_line(self):
        toks = self.tokens()
        for f in checked_files():
            text = f.read_text(errors="replace").lower()
            for t in toks:
                self.assertNotIn(t, text, f"{f.relative_to(REPO)} names the reference ({t!r})")
        doc_lines = (REPO / "docs" / "FILM_REFERENCE.md").read_text().lower().splitlines()
        hits = [i for i, line in enumerate(doc_lines) if any(t in line for t in toks)]
        self.assertEqual(len(hits), 1, "the reference may appear only on the Kaynak line")
        self.assertIn("**kaynak:**", doc_lines[hits[0]])

    def test_local_stock_names_not_in_repo_files(self):
        m = paths.manifest_path()
        if not m.exists():
            self.skipTest("no local manifest on this machine")
        pairs = json.loads(m.read_text()).get("pairs", {})
        # print is null for a slide (reversal) pair — scanned directly, no paper.
        names = {v for p in pairs.values() for k, v in p.items()
                 if k in ("negative", "print") and isinstance(v, str)}
        if not names:
            self.skipTest("local manifest has no pairs yet")
        files = checked_files() + [REPO / "docs" / "FILM_REFERENCE.md"]
        for f in files:
            text = f.read_text(errors="replace").lower()
            for n in names:
                self.assertNotIn(n.lower(), text, f"{f.relative_to(REPO)} contains a local stock name")


class ToolDirContentTest(unittest.TestCase):
    def test_only_tool_file_types(self):
        for f in tool_files():
            self.assertIn(f.suffix, ALLOWED_SUFFIXES, f"unexpected file in tools/film-ref: {f}")
            if f.suffix == ".json" and f.parent == TOOLS:
                self.assertIn(f.name, ALLOWED_JSON, f)
            self.assertLess(f.stat().st_size, 256 * 1024, f"{f} is suspiciously large")

    def test_no_pack_or_table_files_anywhere_in_tools(self):
        for f in tool_files():
            self.assertNotIn(f.suffix, {".rfp", ".f16", ".f32"}, f"film pack/table in the repository: {f}")

    def test_no_local_dirs_inside_tools(self):
        for name in ("golden", "src", "venv", "tables", "packs"):
            self.assertFalse((TOOLS / name).exists(), f"tools/film-ref/{name} must live in the local dir")


if __name__ == "__main__":
    unittest.main()

"""Reads the pinned reference source (URL + commit) from docs/FILM_REFERENCE.md.

The repository keeps the URL only on the documented 'Kaynak' line; tools
parse it from there (or take --source-url/--commit overrides) so no tool
file names the reference project.
"""

from __future__ import annotations

import re
from pathlib import Path

from .paths import REPO_ROOT

DOC = REPO_ROOT / "docs" / "FILM_REFERENCE.md"
_LINE = re.compile(r"^\s*-\s*\*\*Kaynak:\*\*\s*<?(?P<url>https?://[^\s>]+)>?.*?`(?P<commit>[0-9a-f]{40})`")


def parse_source(text: str) -> tuple[str, str]:
    for line in text.splitlines():
        m = _LINE.match(line)
        if m:
            return m.group("url"), m.group("commit")
    raise ValueError("no '- **Kaynak:** <url> ... `<40-hex commit>`' line found")


def pinned_source(doc: Path = DOC) -> tuple[str, str]:
    return parse_source(doc.read_text())

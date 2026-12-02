#!/bin/bash
# Ritimcraw film reference step of the desktop gate (WP 6.1).
#
# 1. tools/film-ref unit tests (reference venv python if present, else python3;
#    no python at all -> skipped).
# 2. Local goldens present -> manifest hash check + regenerate every pair from
#    the pinned reference into a temp dir + compare at the 'exact' tier.
#    No local reference -> "atlandı (yerel referans yok)", NOT a failure.
#    RITIMCRAW_FILMREF_SKIP=1 skips step 2 on purpose.
# Never prints the doctest status word, so the gate's doctest count is unchanged.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
HOME_DIR="${RITIMCRAW_FILMREF_HOME:-$HOME/.ritimcraw-dev/film-ref}"
VPY="$HOME_DIR/venv/bin/python"

if [ -x "$VPY" ]; then PY="$VPY"
elif command -v python3 >/dev/null 2>&1; then PY="$(command -v python3)"
else echo "film-ref: atlandı (python3 yok)"; exit 0; fi

echo "film-ref: unit tests ($PY)"
# pipefail: a failing unittest run fails the pipeline despite tail.
if ! (cd "$HERE" && "$PY" -m unittest discover -s tests -t . 2>&1 | tail -n 4); then
  echo "film-ref: unit tests FAILED"; exit 1
fi

if [ "${RITIMCRAW_FILMREF_SKIP:-0}" = "1" ]; then
  echo "film-ref: referans karşılaştırması atlandı (RITIMCRAW_FILMREF_SKIP=1)"; exit 0
fi
if [ ! -f "$HOME_DIR/manifest.json" ] || [ ! -d "$HOME_DIR/golden" ] || [ ! -x "$VPY" ]; then
  echo "film-ref: atlandı (yerel referans yok: $HOME_DIR)"; exit 0
fi

echo "film-ref: golden hash check"
python3 "$HERE/compare.py" --verify-manifest --home "$HOME_DIR" || { echo "film-ref: golden hash FAILED"; exit 1; }

TMP="$(mktemp -d "${TMPDIR:-/tmp}/ritimcraw-filmref.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
echo "film-ref: regenerate from pinned reference -> $TMP"
"$VPY" -I "$HERE/generate.py" --home "$HOME_DIR" --into "$TMP" | sed 's/^/  /' \
  || { echo "film-ref: regeneration FAILED"; exit 1; }
"$PY" "$HERE/compare.py" --roots "$HOME_DIR/golden" "$TMP" --tier exact --show fail \
  || { echo "film-ref: reference drifted from golden (exact tier) FAILED"; exit 1; }
echo "film-ref: OK"

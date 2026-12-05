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

# WP 6.3: the C++ film stage (the GLES FILM_STAGE shader's math twin) against
# the local goldens at the `gpu` tier — only when the local tables exist.
TABLES="$HOME_DIR/tables"
if [ -n "${FILM_STAGE_EVAL:-}" ] && [ -x "${FILM_STAGE_EVAL:-}" ] && [ -f "$TABLES/index.json" ] && [ -d "$HOME_DIR/golden" ]; then
  STMP="$(mktemp -d "${TMPDIR:-/tmp}/ritimcraw-filmstage.XXXXXX")"
  "$PY" -I -c 'import json,struct,sys; p=json.load(open(sys.argv[1]))["patches"]; open(sys.argv[2],"wb").write(b"".join(struct.pack("<3f",*x["dwg_linear"]) for x in p))' \
    "$HERE/patches.json" "$STMP/in.f32" || { echo "film-stage: patch input FAILED"; rm -rf "$STMP"; exit 1; }
  for T in "$TABLES"/*.lut3d.f16; do
    [ -f "$T" ] || continue
    CODE="$(basename "$T" .lut3d.f16)"
    [ -d "$HOME_DIR/golden/$CODE" ] || continue
    # (2026-12-05) the pair's own grid size from the tables index (49
    # default; 57/65/81 where the table tier needed more).
    SIZE="$("$PY" -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["pairs"].get(sys.argv[2], {}).get("descriptor", {}).get("size", 49))' \
      "$TABLES/index.json" "$CODE" 2>/dev/null || echo 49)"
    "$FILM_STAGE_EVAL" "$T" "$SIZE" "$STMP/in.f32" "$STMP/$CODE.f32" || { echo "film-stage: $CODE eval FAILED"; rm -rf "$STMP"; exit 1; }
    if ! "$PY" "$HERE/compare.py" "$HOME_DIR/golden/$CODE" "$STMP/$CODE.f32" --tier gpu 2>&1 | tail -n 2 | sed "s/^/  film-stage $CODE: /"; then
      echo "film-stage: $CODE gpu tier FAILED"; rm -rf "$STMP"; exit 1
    fi
  done
  rm -rf "$STMP"
else
  echo "film-stage: gpu katmanı atlandı (yerel tablo yok)"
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

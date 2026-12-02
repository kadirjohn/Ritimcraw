#!/bin/bash
# Ritimcraw film reference — local install (WP 6.1). Thin wrapper; see setup.py.
# Everything lands in ${RITIMCRAW_FILMREF_HOME:-~/.ritimcraw-dev/film-ref}, never in the repo.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
exec python3 "$HERE/setup.py" "$@"

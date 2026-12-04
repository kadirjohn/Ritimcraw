#!/bin/bash
# Writes the update.json release asset for a signed Ritimcraw APK (WP 12.2).
# The shape is exactly what com.ritim.ritimcraw.update.UpdateManifest parses:
#
#   { "versionCode": 3, "versionName": "1.0", "minSdk": 34,
#     "apkName": "Ritimcraw-1.0.apk", "apkSha256": "<64 hex>",
#     "apkSize": 12345678, "signingCertSha256": ["<64 hex>"], "notes": "..." }
#
# Usage: bash tools/make-release-manifest.sh <apk> [notes-file]
#   - versionCode / versionName / minSdk: `aapt2 dump badging`
#   - signer certificate SHA-256(s):      `apksigner verify --print-certs`
#   - APK SHA-256:                        `shasum -a 256`
#   - notes: the notes file's text (UTF-8), empty when omitted.
# Output: update.json next to the APK (override with UPDATE_JSON_OUT=<path>).
# Upload update.json and the APK (same file name) to the same GitHub release.
# Needs ANDROID_HOME (or ANDROID_SDK_ROOT) with build-tools, and python3.

set -euo pipefail

die() { echo "make-release-manifest: $*" >&2; exit 1; }

[ $# -ge 1 ] && [ $# -le 2 ] || die "usage: $0 <apk> [notes-file]"
APK="$1"
NOTES_FILE="${2:-}"
[ -f "$APK" ] || die "no such APK: $APK"
[ -z "$NOTES_FILE" ] || [ -f "$NOTES_FILE" ] || die "no such notes file: $NOTES_FILE"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$SDK" ] || die "set ANDROID_HOME"
# Newest build-tools that has both tools (version-sorted directory names).
BT=""
for d in $(ls -1 "$SDK/build-tools" 2>/dev/null | sort -t. -k1,1n -k2,2n -k3,3n); do
  if [ -x "$SDK/build-tools/$d/aapt2" ] && [ -e "$SDK/build-tools/$d/apksigner" ]; then
    BT="$SDK/build-tools/$d"
  fi
done
[ -n "$BT" ] || die "no build-tools with aapt2 + apksigner under $SDK/build-tools"
command -v python3 >/dev/null || die "python3 is required (JSON encoding)"

APK_NAME="$(basename "$APK")"
[[ "$APK_NAME" =~ ^[A-Za-z0-9._-]{1,200}\.apk$ ]] \
  || die "APK file name must match [A-Za-z0-9._-]+.apk (it is the release asset name): $APK_NAME"

BADGING="$("$BT/aapt2" dump badging "$APK")" || die "aapt2 dump badging failed"
PKG_LINE="$(printf '%s\n' "$BADGING" | grep -m1 '^package:')" || die "no package line in badging"
VERSION_CODE="$(printf '%s\n' "$PKG_LINE" | sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p")"
VERSION_NAME="$(printf '%s\n' "$PKG_LINE" | sed -n "s/.* versionName='\([^']*\)'.*/\1/p")"
MIN_SDK="$(printf '%s\n' "$BADGING" | sed -nE "s/^(minSdkVersion|sdkVersion):'([0-9]+)'.*/\2/p" | head -1)"
[ -n "$VERSION_CODE" ] || die "versionCode not found"
[ -n "$VERSION_NAME" ] || die "versionName not found"
[ -n "$MIN_SDK" ] || die "minSdk (sdkVersion) not found"

CERTS_OUT="$("$BT/apksigner" verify --print-certs "$APK")" || die "apksigner verify failed (unsigned or broken APK?)"
CERTS="$(printf '%s\n' "$CERTS_OUT" \
  | sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: *\([0-9a-fA-F:]*\).*/\1/p' \
  | tr -d ':' | tr 'A-F' 'a-f' | sort -u)"
[ -n "$CERTS" ] || die "no signer certificate SHA-256 in apksigner output"

APK_SHA="$(shasum -a 256 "$APK" | awk '{print $1}')"
APK_SIZE="$(wc -c < "$APK" | tr -d ' ')"

OUT="${UPDATE_JSON_OUT:-$(dirname "$APK")/update.json}"

python3 -I - "$OUT" "$VERSION_CODE" "$VERSION_NAME" "$MIN_SDK" "$APK_NAME" "$APK_SHA" "$APK_SIZE" \
  "$NOTES_FILE" "$CERTS" <<'PY'
import json, sys
out, code, name, min_sdk, apk_name, sha, size, notes_file, certs = sys.argv[1:10]
notes = ""
if notes_file:
    with open(notes_file, encoding="utf-8") as f:
        notes = f.read().strip()
manifest = {
    "versionCode": int(code),
    "versionName": name,
    "minSdk": int(min_sdk),
    "apkName": apk_name,
    "apkSha256": sha.lower(),
    "apkSize": int(size),
    "signingCertSha256": [c for c in certs.split() if c],
    "notes": notes,
}
with open(out, "w", encoding="utf-8") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY

echo "wrote $OUT"
echo "  versionCode=$VERSION_CODE versionName=$VERSION_NAME minSdk=$MIN_SDK"
echo "  apk=$APK_NAME size=$APK_SIZE sha256=$APK_SHA"
echo "  signers: $(printf '%s ' $CERTS)"

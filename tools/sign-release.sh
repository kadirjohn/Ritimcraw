#!/usr/bin/env bash
# Signs a Ritimcraw release APK with the owner's release key.
#
#   tools/sign-release.sh --make-lineage
#       One time: writes the rotation lineage debug key -> release key, so
#       installs that were signed with the debug key update in place
#       (APK Signature Scheme v3.1 key rotation; data is kept).
#
#   tools/sign-release.sh [unsigned.apk] [out.apk]
#       Signs (default: app/build/outputs/apk/release/app-release-unsigned.apk
#       -> app/build/outputs/apk/release/app-release.apk). When the lineage
#       file exists the APK carries it; otherwise only the release key signs.
#
# Key material never lives in the repo:
#   RITIMCRAW_KEYSTORE  default ~/.ritimcraw-dev/release.jks (alias ritimcraw)
#   RITIMCRAW_LINEAGE   default ~/.ritimcraw-dev/release.lineage
#   RITIMCRAW_KS_PASS   keystore password; when unset apksigner asks for it.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
KS="${RITIMCRAW_KEYSTORE:-$HOME/.ritimcraw-dev/release.jks}"
ALIAS="${RITIMCRAW_KEY_ALIAS:-ritimcraw}"
LINEAGE="${RITIMCRAW_LINEAGE:-$HOME/.ritimcraw-dev/release.lineage}"
DEBUG_KS="$HOME/.android/debug.keystore"

die() { echo "sign-release: $*" >&2; exit 1; }

BT=""
for d in $(ls "$SDK/build-tools" 2>/dev/null | sort -V -r); do
  if [ -e "$SDK/build-tools/$d/apksigner" ] && [ -x "$SDK/build-tools/$d/zipalign" ]; then BT="$SDK/build-tools/$d"; break; fi
done
[ -n "$BT" ] || die "no build-tools with apksigner + zipalign under $SDK/build-tools"
[ -f "$KS" ] || die "release keystore not found: $KS"

if [ -n "${RITIMCRAW_KS_PASS:-}" ]; then NEW_PASS=(--ks-pass env:RITIMCRAW_KS_PASS); else NEW_PASS=(); fi
NEW_SIGNER=(--ks "$KS" --ks-key-alias "$ALIAS" ${NEW_PASS[@]+"${NEW_PASS[@]}"})
OLD_SIGNER=(--ks "$DEBUG_KS" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android)

if [ "${1:-}" = "--make-lineage" ]; then
  [ -f "$DEBUG_KS" ] || die "debug keystore not found: $DEBUG_KS"
  [ -e "$LINEAGE" ] && die "lineage already exists: $LINEAGE (delete it first to recreate)"
  "$BT/apksigner" rotate --out "$LINEAGE" --old-signer "${OLD_SIGNER[@]}" --new-signer "${NEW_SIGNER[@]}"
  echo "lineage written: $LINEAGE (back it up together with the keystore)"
  exit 0
fi

IN="${1:-$ROOT/app/build/outputs/apk/release/app-release-unsigned.apk}"
OUT="${2:-$ROOT/app/build/outputs/apk/release/app-release.apk}"
[ -f "$IN" ] || die "input APK not found: $IN (run :app:assembleRelease first)"

ALIGNED="$(mktemp -t ritimcraw-aligned).apk"
trap 'rm -f "$ALIGNED"' EXIT
"$BT/zipalign" -f -p 4 "$IN" "$ALIGNED"

if [ -f "$LINEAGE" ]; then
  [ -f "$DEBUG_KS" ] || die "lineage present but debug keystore missing: $DEBUG_KS"
  "$BT/apksigner" sign --lineage "$LINEAGE" "${OLD_SIGNER[@]}" --next-signer "${NEW_SIGNER[@]}" --out "$OUT" "$ALIGNED"
else
  "$BT/apksigner" sign "${NEW_SIGNER[@]}" --out "$OUT" "$ALIGNED"
fi
"$BT/apksigner" verify --verbose --print-certs "$OUT" | grep -E "Verified using|Signer #|SHA-256" || true
echo "signed: $OUT"

#!/usr/bin/env bash
# Damavand-rust: fetch the prebuilt xray-rust Android library (AAR) for
# the pinned stock version and verify it against the release SHA256SUMS.
# Same pattern as tools/get-cores.sh: download + checksum, never trust
# an unverified binary. CI runs this; local builds can run it too.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AAR_VERSION="0.10.1"
AAR_NAME="xray-rust-mobile-${AAR_VERSION}.aar"
OUT="$ROOT/app/libs/$AAR_NAME"
BASE="https://github.com/aimalygin/xray-rust-mobile/releases/download/v${AAR_VERSION}"

mkdir -p "$ROOT/app/libs"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

curl -fsSL --retry 8 --retry-delay 10 --retry-all-errors \
  -o "$TMP/SHA256SUMS" "$BASE/SHA256SUMS"
# SHA256SUMS lines are "<hash>  <filename>" or "<hash> *<file>".
want=$(awk -v a="$AAR_NAME" '{ f=$2; sub(/^\*/, "", f); if (f == a) print $1 }' "$TMP/SHA256SUMS")
[ -n "${want:-}" ] || { echo "$AAR_NAME is not in v$AAR_VERSION SHA256SUMS" >&2; exit 1; }

if [ -s "$OUT" ] && [ "$(sha256sum "$OUT" | awk '{print $1}')" = "$want" ]; then
  echo "$AAR_NAME already present and verified."
  exit 0
fi
curl -fsSL --retry 8 --retry-delay 10 --retry-all-errors -o "$OUT" "$BASE/$AAR_NAME"
got=$(sha256sum "$OUT" | awk '{print $1}')
[ "$got" = "$want" ] || { echo "$AAR_NAME checksum mismatch: got $got want $want" >&2; exit 1; }
echo "verified $AAR_NAME ($(stat -c%s "$OUT") bytes)"

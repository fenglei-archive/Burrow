#!/usr/bin/env bash
# Downloads the three runtime/compile libraries at the exact pinned versions and verifies SHA-256.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p libs

fetch() {
  local name="$1" url="$2" want="$3"
  local dest="libs/$name"
  if [ -f "$dest" ] && [ "$(sha256sum "$dest" | cut -d' ' -f1)" = "$want" ]; then
    echo "[ok] $name"
    return
  fi
  echo "[download] $name"
  curl -fL --retry 3 --connect-timeout 20 -o "$dest.part" "$url"
  local got
  got="$(sha256sum "$dest.part" | cut -d' ' -f1)"
  if [ "$got" != "$want" ]; then
    rm -f "$dest.part"
    echo "SHA-256 mismatch for $name: got $got, want $want" >&2
    exit 1
  fi
  mv "$dest.part" "$dest"
  echo "[ok] $name ($got)"
}

# BouncyCastle lightweight crypto API (copied crypto kernel depends on it)
fetch bcprov-jdk18on-1.78.1.jar \
  https://repo1.maven.org/maven2/org/bouncycastle/bcprov-jdk18on/1.78.1/bcprov-jdk18on-1.78.1.jar \
  add5915e6acfc6ab5836e1fd8a5e21c6488536a8c1f21f386eeb3bf280b702d7
# FlatLaf modern Swing look and feel
fetch flatlaf-3.5.4.jar \
  https://repo1.maven.org/maven2/com/formdev/flatlaf/3.5.4/flatlaf-3.5.4.jar \
  3c34b6aeb2f170a954c4358647eb43b68b447a2c351ff311072f7157a5d4e2fe
# org.json (same version as the Android crypto kernel build)
fetch json-20240303.jar \
  https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar \
  3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed

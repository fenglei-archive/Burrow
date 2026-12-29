#!/usr/bin/env bash
# Downloads and verifies the Windows x64 runtime used inside the self-contained ZIP:
#   * Eclipse Temurin JRE 17.0.21.1+2 (Adoptium)
#   * Tor Expert Bundle 16.0.4 (Windows x86_64, contains tor.exe + GeoIP + pluggable transports)
# The checksums below are pinned; update them deliberately when bumping versions.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/downloads windows-runtime build/runtime-tmp

JRE_NAME="OpenJDK17U-jre_x64_windows_hotspot_17.0.21.1_2.zip"
JRE_URL="https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/$JRE_NAME"
JRE_SHA="739d8f2fd286dc2736d55cc8c9260980baefd275ad48cda242335bb0f08e0795"
TOR_NAME="tor-expert-bundle-windows-x86_64-16.0.4.tar.gz"
TOR_URL="https://dist.torproject.org/torbrowser/16.0.4/$TOR_NAME"
TOR_SHA="a604c095282582fb7a466a47c945715f0ea148cbe8bbfe71a070970c702dbbd9"

get() {
  local name="$1" url="$2" want="$3"
  local cache="build/downloads/$name"
  if [ -f "$cache" ] && [ "$(sha256sum "$cache" | cut -d' ' -f1)" = "$want" ]; then
    echo "[cache] $name"
    return
  fi
  echo "[download] $name"
  curl -fL --retry 3 --connect-timeout 20 -o "$cache.part" "$url"
  local got
  got="$(sha256sum "$cache.part" | cut -d' ' -f1)"
  if [ "$got" != "$want" ]; then
    rm -f "$cache.part"
    echo "SHA-256 mismatch for $name: got $got, want $want" >&2
    exit 1
  fi
  mv "$cache.part" "$cache"
  echo "[ok] $name ($got)"
}

get "$JRE_NAME" "$JRE_URL" "$JRE_SHA"
get "$TOR_NAME" "$TOR_URL" "$TOR_SHA"

if [ ! -f windows-runtime/jre/bin/javaw.exe ]; then
  rm -rf build/runtime-tmp/jre && mkdir -p build/runtime-tmp/jre
  unzip -q "build/downloads/$JRE_NAME" -d build/runtime-tmp/jre
  JRE_DIR="$(find build/runtime-tmp/jre -maxdepth 2 -name release -printf '%h\n' | head -1)"
  if [ -z "$JRE_DIR" ]; then echo "JRE archive layout not recognised" >&2; exit 1; fi
  rm -rf windows-runtime/jre
  mv "$JRE_DIR" windows-runtime/jre
fi

if [ ! -f windows-runtime/tor-bundle/tor/tor.exe ]; then
  rm -rf windows-runtime/tor-bundle && mkdir -p windows-runtime/tor-bundle
  tar xzf "build/downloads/$TOR_NAME" -C windows-runtime/tor-bundle
fi

test -f windows-runtime/jre/bin/javaw.exe
test -f windows-runtime/tor-bundle/tor/tor.exe
test -f windows-runtime/tor-bundle/data/geoip
if [ ! -f windows-runtime/i2p/i2pd.exe ]; then
  bash scripts/fetch-i2p-runtime.sh
fi
test -f windows-runtime/i2p/i2pd.exe
echo "Windows runtime ready:"
du -sh windows-runtime/jre windows-runtime/tor-bundle windows-runtime/i2p

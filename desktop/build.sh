#!/usr/bin/env bash
# burrowin desktop reproducible build:
#   1. compile Java 17 sources
#   2. create deterministic burrowin.jar (thin jar + manifest Class-Path)
#   3. assemble self-contained Windows x64 package (JRE + Tor Expert Bundle if cached)
#   4. create deterministic zip in dist/ and SHA256SUMS
set -euo pipefail
cd "$(dirname "$0")"

VERSION="$(tr -d '\r\n' < VERSION)"
PKG="burrowin-v${VERSION}-win64"
JAR="burrowin.jar"
LIBS=(bcprov-jdk18on-1.78.1.jar flatlaf-3.5.4.jar json-20240303.jar)
BUNDLE_RUNTIME="${BUNDLE_WINDOWS_RUNTIME:-1}"

for lib in "${LIBS[@]}"; do
  if [ ! -f "libs/$lib" ]; then
    echo "missing libs/$lib — run: bash scripts/fetch-dependencies.sh" >&2
    exit 1
  fi
done

echo "[1/5] compile"
rm -rf build/classes build/test-classes
mkdir -p build/classes
javac --release 17 -encoding UTF-8 -cp 'libs/*' -d build/classes $(find src -name '*.java')

echo "[2/5] jar"
cat > build/MANIFEST.MF <<MANIFEST
Manifest-Version: 1.0
Main-Class: org.securechat.desktop.ui.BurrowApp
Implementation-Title: burrowin
Implementation-Version: ${VERSION}
Implementation-Vendor: Burrow project
Class-Path: libs/bcprov-jdk18on-1.78.1.jar  libs/flatlaf-3.5.4.jar  libs/json-20240303.jar

MANIFEST
jar --create --file "build/$JAR" --manifest build/MANIFEST.MF \
  --date=2026-01-01T00:00:00Z -C build/classes .
# jar adds a default manifest; make sure our Main-Class is present and deterministic enough for this build.

echo "[3/5] stage Windows package"
rm -rf build/package
STAGE="build/package/$PKG"
mkdir -p "$STAGE/libs"
cp "build/$JAR" "$STAGE/$JAR"
for lib in "${LIBS[@]}"; do cp "libs/$lib" "$STAGE/libs/$lib"; done
cp packaging/windows/README-WINDOWS.txt packaging/windows/RELEASE-NOTES.md \
   packaging/windows/PRIVACY-POLICY.md packaging/windows/THIRD-PARTY-NOTICES.txt \
   packaging/windows/burrowin.bat packaging/windows/run.bat packaging/windows/burrowin-debug.bat \
   README.md MSIX-STORE-CHECKLIST.md VERSION "$STAGE/"

if command -v makensis >/dev/null 2>&1; then
  echo "      building native burrowin.exe launcher"
  mkdir -p build/launcher
  makensis packaging/windows/launcher.nsi
  cp build/launcher/burrowin.exe "$STAGE/burrowin.exe"
else
  echo "      WARNING: NSIS not found; package has burrowin.bat but no burrowin.exe" >&2
fi

HAS_RUNTIME=0
if [ "$BUNDLE_RUNTIME" = "1" ] && [ -f windows-runtime/jre/bin/javaw.exe ] \
   && [ -f windows-runtime/tor-bundle/tor/tor.exe ]; then
  echo "      bundling Windows JRE + Tor Expert Bundle"
  cp -a windows-runtime/jre "$STAGE/jre"
  mkdir -p "$STAGE/tor"
  cp -a windows-runtime/tor-bundle/tor/. "$STAGE/tor/"
  cp -a windows-runtime/tor-bundle/data/geoip "$STAGE/tor/geoip"
  cp -a windows-runtime/tor-bundle/data/geoip6 "$STAGE/tor/geoip6"
  [ -f windows-runtime/tor-bundle/data/torrc-defaults ] && cp "windows-runtime/tor-bundle/data/torrc-defaults" "$STAGE/tor/torrc-defaults"
  [ -d windows-runtime/tor-bundle/docs ] && cp -a windows-runtime/tor-bundle/docs "$STAGE/tor/docs"
  if [ -d windows-runtime/i2p ] && [ -f windows-runtime/i2p/i2pd.exe ]; then
    echo "      bundling i2pd Windows runtime"
    cp -a windows-runtime/i2p "$STAGE/i2p"
  else
    echo "      WARNING: Windows i2pd runtime not found; I2P will use external SAM only." >&2
  fi
  HAS_RUNTIME=1
else
  echo "      WARNING: Windows runtime cache not found; building a smaller package without jre/tor." >&2
  echo "               Run: bash scripts/fetch-windows-runtime.sh" >&2
fi

# Windows batch files and the plain-text Windows readme should use CRLF in the zip.
python3 - "$STAGE" <<'PY'
import os, sys
stage = sys.argv[1]
for name in ("burrowin.bat", "run.bat", "burrowin-debug.bat", "README-WINDOWS.txt"):
    p = os.path.join(stage, name)
    if not os.path.exists(p):
        continue
    data = open(p, "rb").read().replace(b"\r\n", b"\n").replace(b"\r", b"\n").replace(b"\n", b"\r\n")
    open(p, "wb").write(data)
PY

# Normalise mtimes; make_zip.py also pins zip entry timestamps.
find "$STAGE" -exec touch -t 202601010000.00 {} +

echo "[4/5] zip + dist copies"
mkdir -p dist build/test-logs
rm -f "dist/$PKG.zip"
python3 scripts/make_zip.py "$STAGE" "dist/$PKG.zip"

rm -rf dist/libs
mkdir -p dist/libs
cp "build/$JAR" "dist/$JAR"
for lib in "${LIBS[@]}"; do cp "libs/$lib" "dist/libs/$lib"; done

if command -v makensis >/dev/null 2>&1 && [ -f "$STAGE/burrowin.exe" ]; then
  echo "      building NSIS setup.exe"
  makensis -DVERSION="$VERSION" -DSTAGE="$PWD/$STAGE" packaging/windows/installer.nsi
else
  echo "      WARNING: NSIS not found; setup.exe was not built" >&2
fi

echo "[5/5] SHA-256"
(
  cd dist
  sha256sum "$PKG.zip" "$JAR" "libs/${LIBS[0]}" "libs/${LIBS[1]}" "libs/${LIBS[2]}"
  [ -f "burrowin-v${VERSION}-win64-setup.exe" ] && sha256sum "burrowin-v${VERSION}-win64-setup.exe"
) > "dist/SHA256SUMS-${VERSION}.txt"

echo
echo "built: dist/$PKG.zip"
echo "built: dist/$JAR + dist/libs/"
echo "built: dist/SHA256SUMS-${VERSION}.txt"
echo "windows runtime bundled: $HAS_RUNTIME"
ls -lh "dist/$PKG.zip" "dist/$JAR" "dist/SHA256SUMS-${VERSION}.txt"
cat "dist/SHA256SUMS-${VERSION}.txt"

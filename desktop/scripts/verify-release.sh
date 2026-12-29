#!/usr/bin/env bash
# Verifies the built zip and records machine-readable evidence.
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="$(tr -d '\r\n' < VERSION)"
ZIP="dist/burrowin-v${VERSION}-win64.zip"
PKG="burrowin-v${VERSION}-win64"
[ -f "$ZIP" ] || { echo "missing $ZIP" >&2; exit 1; }
echo "== zip test =="
unzip -tq "$ZIP"
echo "== key entries =="
unzip -l "$ZIP" | grep -E "(burrowin\.jar|libs/|jre/bin/javaw\.exe|jre/bin/java\.exe|tor/tor\.exe|tor/lyrebird\.exe|tor/pluggable_transports/lyrebird\.exe|tor/geoip|burrowin\.bat|run\.bat|README-WINDOWS\.txt|RELEASE-NOTES\.md|PRIVACY-POLICY\.md|THIRD-PARTY-NOTICES\.txt)" | sed -n '1,30p'
echo "== jar manifest =="
unzip -p "$ZIP" "$PKG/burrowin.jar" > build/release-burrowin.jar
unzip -p build/release-burrowin.jar META-INF/MANIFEST.MF | tee build/test-logs/jar-manifest.txt
echo "== class presence =="
unzip -l build/release-burrowin.jar | grep -E "org/securechat/desktop/(ui/BurrowApp|ui/MainFrame|core/BurrowCore|crypto/Session)\.class"
echo "== main class from packaged jar (manifest Class-Path resolves inside package) =="
rm -rf build/release-test && mkdir -p build/release-test
unzip -q "$ZIP" "burrowin-v${VERSION}-win64/burrowin.jar" "burrowin-v${VERSION}-win64/libs/*" -d build/release-test
java -Djava.awt.headless=true -jar "build/release-test/$PKG/burrowin.jar" --version | tee build/test-logs/packaged-version.log
echo "== checksums =="
( cd dist && sha256sum -c "SHA256SUMS-${VERSION}.txt" )
echo "== sizes =="
ls -lh "$ZIP" dist/burrowin.jar "dist/SHA256SUMS-${VERSION}.txt"
echo "verification OK"

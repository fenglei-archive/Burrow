#!/usr/bin/env bash
# Fetch the pinned i2pd Windows x64 runtime used by the I2P dual-channel inbox.
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="3.0.0"
ZIP="windows-runtime/i2p/i2pd.zip"
URL="https://github.com/PurpleI2P/i2pd/releases/download/${VERSION}/i2pd_3.0.0_win64_mingw.zip"
EXPECT="973abdd5793e05cd21171ee701f3e2603d756543872dfb81d0a5c2d1a3ff3fb3"
mkdir -p windows-runtime/i2p
if [ ! -f "$ZIP" ]; then
  curl -L --retry 5 --retry-all-errors -o "$ZIP" "$URL"
fi
echo "$EXPECT  $ZIP" | sha256sum -c -
rm -rf windows-runtime/i2p/extract
mkdir -p windows-runtime/i2p/extract
unzip -q -o "$ZIP" 'i2pd.exe' 'README.txt' 'contrib/certificates/*' -d windows-runtime/i2p/extract
cp windows-runtime/i2p/extract/i2pd.exe windows-runtime/i2p/
cp windows-runtime/i2p/extract/README.txt windows-runtime/i2p/ 2>/dev/null || true
rm -rf windows-runtime/i2p/certificates
cp -a windows-runtime/i2p/extract/contrib/certificates windows-runtime/i2p/
rm -rf windows-runtime/i2p/extract
echo "i2pd runtime ready: windows-runtime/i2p/i2pd.exe"

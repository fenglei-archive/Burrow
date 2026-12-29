#!/usr/bin/env bash
# 无 Gradle 构建：javac + D8 + aapt + zipalign + apksigner
set -euo pipefail
cd "$(dirname "$0")"
# 可选参数：版本名 版本号 输出文件名（阶段打包用；省略时读 AndroidManifest.xml）
VERSION_NAME="${1:-}"
VERSION_CODE="${2:-}"
OUT_NAME="${3:-securechat-v10.0.0.apk}"
export PATH=/usr/lib/jvm/java-17-openjdk-arm64/bin:$PATH
AJ35=sdk/android-35/android.jar
AJ32=sdk/android-12/android.jar
BC=sdk-dl/bcprov-jdk18on-1.78.1.jar
ZX=libs/zxing-core-3.5.3.jar
SC=libs/sqlcipher-android-4.7.2.jar
AX=libs/androidx-sqlite-2.2.0.jar
R8=sdk-dl/r8-9.6.3.jar

rm -rf build/app-classes build/jtor-classes build/dex build/app.jar
mkdir -p build/app-classes build/jtor-classes build/dex build/jtor-src

if [ ! -d build/jtor-src/net ]; then
  (cd build/jtor-src && unzip -q ../../libs/tor-sources.jar 'net/*')
fi

echo "[1/7] jtorctl"
javac -encoding UTF-8 -d build/jtor-classes $(find build/jtor-src -name '*.java')

echo "[2/7] TorService"
javac -encoding UTF-8 -cp "$AJ35:build/jtor-classes" -d build/app-classes \
  app/java/org/torproject/jni/TorService.java

echo "[3/7] app"
javac -encoding UTF-8 -cp "$AJ35:$BC:$ZX:$SC:$AX:build/app-classes:build/jtor-classes" \
  -d build/app-classes $(find app/java/org/securechat/mobile -name '*.java') \
  $(find app/java/org/purplei2p -name '*.java')

echo "[4/7] dex (D8)"
jar cf build/app.jar -C build/app-classes . -C build/jtor-classes .
java -cp "$R8" com.android.tools.r8.D8 --min-api 26 --lib "$AJ35" \
  --output build/dex build/app.jar "$BC" "$ZX" "$SC" "$AX"

echo "[5/7] manifest/resources"
rm -f build/base.apk build/unsigned.apk build/aligned.apk
MANIFEST=app/AndroidManifest.xml
if [ -n "$VERSION_NAME" ] || [ -n "$VERSION_CODE" ]; then
  mkdir -p build/manifest-tmp
  python3 - "$MANIFEST" build/manifest-tmp/AndroidManifest.xml "$VERSION_NAME" "$VERSION_CODE" <<'PYMANIFEST'
import re, sys
src, dst, vn, vc = sys.argv[1:5]
s = open(src, encoding="utf-8").read()
if vc:
    s = re.sub(r'android:versionCode="[^"]*"', 'android:versionCode="%s"' % vc, s, count=1)
if vn:
    s = re.sub(r'android:versionName="[^"]*"', 'android:versionName="%s"' % vn, s, count=1)
open(dst, "w", encoding="utf-8").write(s)
PYMANIFEST
  MANIFEST=build/manifest-tmp/AndroidManifest.xml
fi
aapt package -f -M "$MANIFEST" -S app/res -A app/assets -I "$AJ32" -F build/base.apk

echo "[6/7] assemble"
python3 - <<'PY'
import glob, os, zipfile
base, out = "build/base.apk", "build/unsigned.apk"
if os.path.exists(out):
    os.remove(out)
stamp = (2026, 1, 1, 0, 0, 0)

def zi(name, mode=0o644):
    info = zipfile.ZipInfo(name, date_time=stamp)
    info.external_attr = mode << 16
    return info

with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, "w") as zout:
    for item in zin.infolist():
        if item.is_dir():
            continue
        data = zin.read(item.filename)
        if item.filename == "resources.arsc":
            zout.writestr(zi(item.filename), data, compress_type=zipfile.ZIP_STORED)
        else:
            zout.writestr(zi(item.filename), data, compress_type=zipfile.ZIP_DEFLATED)
    for dex in sorted(glob.glob("build/dex/*.dex")):
        zout.writestr(zi(os.path.basename(dex)), open(dex, "rb").read(),
                      compress_type=zipfile.ZIP_DEFLATED)
    zout.writestr(zi("lib/arm64-v8a/libtor.so", 0o755),
                  open("tor-aar/jni/arm64-v8a/libtor.so", "rb").read(),
                  compress_type=zipfile.ZIP_STORED)
    zout.writestr(zi("lib/arm64-v8a/libsnowflake.so", 0o755),
                  open("libs/snowflake-client-arm64", "rb").read(),
                  compress_type=zipfile.ZIP_STORED)
    zout.writestr(zi("lib/arm64-v8a/libi2pd.so", 0o755),
                  open("libs/libi2pd.so", "rb").read(),
                  compress_type=zipfile.ZIP_STORED)
    zout.writestr(zi("lib/arm64-v8a/libsqlcipher.so", 0o755),
                  open("libs/libsqlcipher-arm64.so", "rb").read(),
                  compress_type=zipfile.ZIP_STORED)
print("assembled", os.path.getsize(out))
PY

zipalign -f -p 4 build/unsigned.apk build/aligned.apk

echo "[7/7] sign"
KEYSTORE="${BURROW_KEYSTORE:-build/release.keystore}"
KEY_ALIAS="${BURROW_KEY_ALIAS:-securechat}"
STORE_PASS="${BURROW_KEYSTORE_PASS:-}"
KEY_PASS="${BURROW_KEY_PASS:-$STORE_PASS}"
if [ -z "$STORE_PASS" ]; then
  echo "缺少签名口令：请设置 BURROW_KEYSTORE_PASS（可选 BURROW_KEY_PASS / BURROW_KEY_ALIAS / BURROW_KEYSTORE）" >&2
  exit 1
fi
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=securechat, OU=Prototype, O=securechat, L=Local, C=CN" >/dev/null 2>&1
fi
OUT="build/$OUT_NAME"
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT" build/aligned.apk
apksigner verify --verbose "$OUT" | head -6
ls -la "$OUT"

#!/usr/bin/env bash
# Compiles everything and runs the headless tests, saving logs under build/test-logs/.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/classes build/test-classes build/test-logs

echo "[test] compile"
rm -rf build/classes build/test-classes
mkdir -p build/classes build/test-classes
javac --release 17 -encoding UTF-8 -cp 'libs/*' -d build/classes $(find src -name '*.java')
javac --release 17 -encoding UTF-8 -cp 'build/classes:libs/*' -d build/test-classes \
  tests/ProtocolTest.java tests/LoopbackNodeTest.java tests/UiSmokeTest.java tests/I2pLoopbackTest.java

echo "[test] crypto protocol vectors"
java -cp 'build/test-classes:build/classes:libs/*' org.securechat.desktop.crypto.ProtocolTest tests/vectors.json \
  | tee build/test-logs/protocol-vectors.log

echo "[test] loopback DM + group + persistence"
timeout 180 java -cp 'build/test-classes:build/classes:libs/*' LoopbackNodeTest \
  | tee build/test-logs/loopback.log

echo "[test] I2P SAM dual-channel DM/group"
timeout 180 java -cp 'build/test-classes:build/classes:libs/*' I2pLoopbackTest \
  | tee build/test-logs/i2p-loopback.log

echo "[test] headless UI component smoke"
java -Djava.awt.headless=true -cp 'build/test-classes:build/classes:libs/*' UiSmokeTest \
  | tee build/test-logs/ui-smoke.log

echo "[test] version"
java -Djava.awt.headless=true -cp 'build/classes:libs/*' org.securechat.desktop.ui.BurrowApp --version \
  | tee build/test-logs/version.log

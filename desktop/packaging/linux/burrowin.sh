#!/usr/bin/env bash
# Linux developer launcher. Windows users should use burrowin.bat.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="java"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JAVA_BIN="$JAVA_HOME/bin/java"; fi
exec "$JAVA_BIN" -Xmx512m -Dfile.encoding=UTF-8 -jar burrowin.jar "$@"

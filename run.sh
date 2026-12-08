#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
CONFIG="$(basename "${1:-config.properties}")"
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/java" ]; then
  for c in "/d/Codes/TendonAI/.gradle/jdk17/jdk-17.0.21.1+2" "$(dirname "$ROOT")/TendonAI/.gradle/jdk17/jdk-17.0.21.1+2"; do
    [ -x "$c/bin/java" ] && JDK="$c" && break
  done
fi
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/java" ]; then
  echo "未找到 JDK 17+，请设置 JAVA_HOME。" >&2
  exit 1
fi
if [ ! -f "$ROOT/out/com/tendonai/backend/Main.class" ]; then
  "$ROOT/build.sh"
fi
cd "$ROOT/out"
exec "$JDK/bin/java" -Dfile.encoding=UTF-8 -cp ".;../lib/*" com.tendonai.backend.Main "$CONFIG"

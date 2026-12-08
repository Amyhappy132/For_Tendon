#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/javac" ]; then
  for c in "/d/Codes/TendonAI/.gradle/jdk17/jdk-17.0.21.1+2" "$(dirname "$ROOT")/TendonAI/.gradle/jdk17/jdk-17.0.21.1+2"; do
    [ -x "$c/bin/javac" ] && JDK="$c" && break
  done
fi
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/javac" ]; then
  echo "未找到 JDK 17+，请设置 JAVA_HOME。" >&2
  exit 1
fi
cd "$ROOT"
mkdir -p out
find src/main/java -name '*.java' > out/sources.txt
"$JDK/bin/javac" -encoding UTF-8 -cp "lib/*" -d out @out/sources.txt
cp config*.properties out/ 2>/dev/null || true
cp -r web/. out/web/
cp -r sql/. out/sql/
echo "编译完成: $ROOT/out"

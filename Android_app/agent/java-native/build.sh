#!/bin/bash
# 编译 Java 原生后端（零第三方依赖）
set -e
cd "$(dirname "$0")"
mkdir -p lib
javac -encoding UTF-8 -d lib *.java
echo "编译完成，class 输出到 lib/（含 Java 原生接口 HospitalAgent 及其实现）"

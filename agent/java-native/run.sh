#!/bin/bash
# 启动 Java 原生后端服务
cd "$(dirname "$0")"
if [ ! -d lib ] || [ ! -f lib/ApiServer.class ]; then
  bash build.sh
fi
PORT=${1:-8000}
echo "启动服务: http://localhost:$PORT"
exec java -cp lib ApiServer "$PORT" ../data/knowledge_base.json

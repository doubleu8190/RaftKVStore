#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
JAR_FILE="$PROJECT_DIR/client/target/client-1.0-jar-with-dependencies.jar"

if [[ ! -f "$JAR_FILE" ]]; then
  echo "Client jar not found; building client module..."
  (cd "$PROJECT_DIR" && mvn -q -pl client -am -DskipTests package)
fi

exec java -cp "$JAR_FILE" cn.ttplatform.wh.benchmark.ClientBenchmark "$@"
